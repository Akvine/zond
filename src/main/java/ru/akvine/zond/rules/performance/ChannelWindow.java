package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Доступный диапазон ByteBuffer. После передачи позиция сдвигается, следующая итерация видит новое состояние. */
public final class ChannelWindow {
    private static final int UNKNOWN = -1;
    private static final int MAX_CHAIN = 12;
    private static final int MAX_EVENTS = 48;
    private static final Set<String> MUTATORS = Set.of(
            "clear", "flip", "rewind", "limit", "position", "compact", "get", "put", "reset");

    private final LocalDefinitions definitions;
    private final int capacity;
    private int position;
    private int limit;

    public ChannelWindow(LocalDefinitions definitions, int capacity, int position, int limit) {
        this.definitions = definitions;
        this.capacity = capacity;
        this.position = position;
        this.limit = limit;
    }

    public static boolean single(MethodCallExpr transfer, LocalDefinitions definitions) {
        Expression buffer = base(transfer.getArgument(0), definitions);
        if (!(buffer instanceof MethodCallExpr creation)) {
            return false;
        }
        ChannelWindow window = initial(creation, definitions, 0);
        if (window == null) {
            return false;
        }
        Node iteration = Loops.enclosingIteration(transfer).orElse(null);
        Node owner = Nodes.enclosingCallable(transfer).orElse(null);
        if (owner == null || !Nodes.isInside(creation, owner)) {
            return false;
        }
        List<MethodCallExpr> events = new ArrayList<>();
        owner.walk(Node.TreeTraversal.POSTORDER, node -> {
            if (!(node instanceof MethodCallExpr call) || events.size() > MAX_EVENTS) {
                return;
            }
            if (call == transfer || call == creation || MUTATORS.contains(call.getNameAsString())
                    && call.getScope().isPresent() && base(call.getScope().get(), definitions) == creation
                    && sameBranch(call, transfer, owner)) {
                events.add(call);
            }
        });
        if (events.size() > MAX_EVENTS) {
            return false;
        }

        // Первый проход может прочитать целый блок. После flip/limit важна длина в последующих проходах.
        ChannelWindow state = null;
        for (int pass = 0; pass < 3; pass++) {
            for (MethodCallExpr event : events) {
                if (pass > 0 && iteration != null && !Nodes.isInside(event, iteration)) {
                    continue;
                }
                if (event == creation) {
                    state = window.copy();
                } else if (state != null && event == transfer) {
                    if (pass > 0 && !state.oneByte()) {
                        return false;
                    }
                    state.position = state.limit;
                } else if (state != null) {
                    state.update(event);
                }
            }
        }
        return state != null;
    }

    public static boolean sameBranch(MethodCallExpr call, MethodCallExpr transfer, Node owner) {
        for (Node node = call; node != null && node != owner; node = node.getParentNode().orElse(null)) {
            if ((node instanceof LambdaExpr || Nodes.isLoop(node)) && !Nodes.isInside(transfer, node)) {
                return false;
            }
            if (node instanceof IfStmt test && !Nodes.isInside(call, test.getCondition())) {
                boolean then = Nodes.isInside(call, test.getThenStmt());
                if (then ? !Nodes.isInside(transfer, test.getThenStmt())
                        : test.getElseStmt().filter(branch -> Nodes.isInside(transfer, branch)).isEmpty()) {
                    return false;
                }
            }
        }
        return true;
    }

    public static Expression base(Expression argument, LocalDefinitions definitions) {
        Expression value = definitions.source(argument);
        for (int depth = 0; depth < MAX_CHAIN && value instanceof MethodCallExpr method
                && MUTATORS.contains(method.getNameAsString()) && method.getScope().isPresent(); depth++) {
            value = definitions.source(method.getScope().get());
        }
        return value;
    }

    public static ChannelWindow initial(MethodCallExpr creation, LocalDefinitions definitions, int depth) {
        if (depth >= MAX_CHAIN) {
            return null;
        }
        String method = creation.getNameAsString();
        if (method.equals("duplicate") && creation.getScope().isPresent()) {
            Expression value = base(creation.getScope().get(), definitions);
            return value instanceof MethodCallExpr parent ? initial(parent, definitions, depth + 1) : null;
        }
        if (creation.getArguments().isEmpty() || !JavaApiTypes.staticOwner(creation, "java.nio.ByteBuffer")) {
            return null;
        }
        if (method.equals("allocate") || method.equals("allocateDirect")) {
            int length = TransferSize.number(creation.getArgument(0), definitions);
            return new ChannelWindow(definitions, length, 0, length);
        }
        if (method.equals("wrap")) {
            int length = TransferSize.length(creation.getArgument(0), definitions);
            if (creation.getArguments().size() == 3) {
                int offset = TransferSize.number(creation.getArgument(1), definitions);
                int count = TransferSize.number(creation.getArgument(2), definitions);
                int end = offset >= 0 && count >= 0 && offset <= Integer.MAX_VALUE - count ? offset + count : UNKNOWN;
                return new ChannelWindow(definitions, length, offset, end);
            }
            return new ChannelWindow(definitions, length, 0, length);
        }
        return null;
    }

    public ChannelWindow copy() {
        return new ChannelWindow(definitions, capacity, position, limit);
    }

    public boolean oneByte() {
        return position >= 0 && limit - position == 1 && (capacity == UNKNOWN || limit <= capacity);
    }

    public void update(MethodCallExpr call) {
        int count = call.getArguments().size();
        switch (call.getNameAsString()) {
            case "clear" -> {
                position = 0;
                limit = capacity;
            }
            case "flip" -> {
                limit = position;
                position = 0;
            }
            case "rewind" -> position = 0;
            case "position" -> {
                if (count == 1) {
                    position = TransferSize.number(call.getArgument(0), definitions);
                }
            }
            case "limit" -> {
                if (count == 1) {
                    limit = TransferSize.number(call.getArgument(0), definitions);
                    position = Math.min(position, limit);
                }
            }
            case "put", "get" -> {
                if (count == 0 || count == 1 && call.getNameAsString().equals("put")
                        && LocalTypes.typeOf(call.getArgument(0)).filter("byte"::equals).isPresent()) {
                    position = position >= 0 && position < Integer.MAX_VALUE ? position + 1 : UNKNOWN;
                } else if (count != 1 || LocalTypes.typeOf(call.getArgument(0)).filter("int"::equals).isEmpty()) {
                    position = UNKNOWN;
                }
            }
            default -> position = UNKNOWN;
        }
    }
}
