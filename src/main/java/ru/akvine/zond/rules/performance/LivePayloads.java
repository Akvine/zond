package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/** Прямолинейные участки. При передаче нескольких аргументов первый нужен до вычисления последнего. */
public final class LivePayloads {
    private static final Set<String> ENCODERS = Set.of("getEncoder", "getUrlEncoder", "getMimeEncoder");
    private final Map<Node, Allocation> locals = new IdentityHashMap<>();
    private final Map<MethodCallExpr, List<Allocation>> byInput = new IdentityHashMap<>();
    private final Set<MethodCallExpr> selections;
    private int clock;

    public LivePayloads(Set<MethodCallExpr> selections) {
        this.selections = selections;
    }

    public static final class Allocation {
        public final MethodCallExpr input;
        public final Expression site;
        public final PayloadSize size;
        public final int born;
        public int lastUse;
        public Node lastRead;
        public boolean cleared;

        public Allocation(MethodCallExpr input, Expression site, PayloadSize size, int born) {
            this.input = input;
            this.site = site;
            this.size = size;
            this.born = born;
            this.lastUse = born;
            this.lastRead = site;
        }

        public void read(Node use, int position) {
            lastRead = use;
            lastUse = position;
        }
    }

    public record Peak(MethodCallExpr input, Expression copy, Node lastUse, int representations, int thirds,
                       boolean references) {
        public String volume() {
            String factor = thirds % 3 == 0 ? Integer.toString(thirds / 3) : thirds + "/3";
            return factor + " × N " + (references ? "ссылок на элементы" : "байт полезных данных");
        }
    }

    public List<Peak> inspect(BlockStmt block) {
        for (Statement statement : block.getStatements()) {
            if (statement.isExpressionStmt()) {
                evaluate(statement.asExpressionStmt().getExpression(), 0);
            } else if (statement.isReturnStmt()) {
                statement.asReturnStmt().getExpression().ifPresent(expression -> evaluate(expression, 0));
                break;
            } else if (statement.isThrowStmt() || statement.isBreakStmt() || statement.isContinueStmt()) {
                break;
            }
        }
        List<Peak> result = new ArrayList<>();
        for (List<Allocation> values : byInput.values()) {
            if (values.size() > 1) {
                Peak peak = peak(values);
                if (peak != null) {
                    result.add(peak);
                }
            }
        }
        return result;
    }

    public Peak peak(List<Allocation> values) {
        PriorityQueue<Allocation> live = new PriorityQueue<>(Comparator.comparingInt(value -> value.lastUse));
        Peak best = null;
        int thirds = 0;
        for (Allocation value : values) {
            while (!live.isEmpty() && live.element().lastUse < value.born) {
                thirds -= live.remove().size.thirds();
            }
            if (value.lastUse == value.born) {
                continue;
            }
            thirds += value.size.thirds();
            if (!live.isEmpty() && (best == null || best.thirds() < thirds)
                    && !PayloadSize.limited(value.site, value.input)) {
                best = new Peak(value.input, value.site, live.element().lastRead, live.size() + 1, thirds,
                        value.size == PayloadSize.REFERENCES);
            }
            live.add(value);
        }
        return best;
    }

    public Allocation allocate(MethodCallExpr origin, Expression site, PayloadSize size) {
        Allocation value = new Allocation(origin, site, size, ++clock);
        byInput.computeIfAbsent(origin, ignored -> new ArrayList<>()).add(value);
        return value;
    }

    public Allocation evaluate(Expression raw, int depth) {
        if (depth > 48) {
            return null;
        }
        Expression value = Nodes.unwrap(raw);
        if (value instanceof VariableDeclarationExpr declaration) {
            for (VariableDeclarator variable : declaration.getVariables()) {
                Allocation initial = variable.getInitializer().map(init -> evaluate(init, depth + 1)).orElse(null);
                if (initial != null && !ConstantValues.isReassigned(variable)) {
                    locals.put(variable, initial);
                }
            }
            return null;
        }
        if (value.isNameExpr()) {
            Allocation allocation = locals.isEmpty() ? null : locals.get(LocalTypes.findDeclaration(value).orElse(null));
            if (allocation != null && !allocation.cleared) {
                allocation.read(value, ++clock);
                return allocation;
            }
            return null;
        }
        if (value instanceof MethodCallExpr call) {
            if (Evidence.named(call, "reset", "clear") && !locals.isEmpty() && call.getArguments().isEmpty()) {
                Allocation released = call.getScope().flatMap(LocalTypes::findDeclaration).map(locals::get).orElse(null);
                if (released != null && (released.size == PayloadSize.BUFFER || released.size == PayloadSize.REFERENCES)) {
                    released.cleared = true;
                    return null;
                }
            }
            Allocation receiver = call.getScope().map(scope -> evaluate(scope, depth + 1)).orElse(null);
            Allocation first = arguments(call, call.getArguments(), depth);
            if (receiver != null) {
                receiver.read(call, ++clock);
            }
            PayloadSize source = selections.contains(call) ? PayloadSize.REFERENCES : PayloadSize.source(call);
            if (source == PayloadSize.BUFFER) {
                LocalTypes.stableLocal(call.getArgument(0)).ifPresent(buffer ->
                        locals.put(buffer, allocate(call, call, source)));
                return null;
            }
            if (source != null) {
                return allocate(call, call, source);
            }
            return copy(call, receiver, first);
        }
        if (value instanceof ObjectCreationExpr object) {
            Allocation first = arguments(object, object.getArguments(), depth);
            if (first != null && first.size == PayloadSize.REFERENCES && object.getArguments().size() == 1
                    && (LibraryTypes.isType(object, "java.util.ArrayList")
                    || LibraryTypes.isType(object, "java.util.LinkedList"))) {
                return allocate(first.input, object, first.size);
            }
        } else if (value instanceof ArrayInitializerExpr array) {
            arguments(array, array.getValues(), depth);
        } else if (value.isArrayCreationExpr()) {
            value.asArrayCreationExpr().getInitializer().ifPresent(array -> evaluate(array, depth + 1));
        } else if (value.isAssignExpr()) {
            evaluate(value.asAssignExpr().getValue(), depth + 1);
        }
        return null;
    }

    public Allocation arguments(Node call, List<Expression> arguments, int depth) {
        Allocation first = null;
        List<Allocation> consumed = null;
        for (int i = 0; i < arguments.size(); i++) {
            Allocation actual = evaluate(arguments.get(i), depth + 1);
            if (actual != null) {
                if (i == 0) {
                    first = actual;
                }
                if (consumed == null) {
                    consumed = new ArrayList<>();
                }
                consumed.add(actual);
            }
        }
        if (consumed != null) {
            for (Allocation actual : consumed) {
                actual.read(call, ++clock);
            }
        }
        return first;
    }

    public Allocation copy(MethodCallExpr call, Allocation receiver, Allocation first) {
        int count = call.getArguments().size();
        if (receiver != null) {
            if (receiver.size == PayloadSize.REFERENCES && Evidence.named(call, "clear", "removeAll", "retainAll")) {
                receiver.cleared = true;
            }
            if (count == 0 && receiver.size == PayloadSize.BUFFER && Evidence.named(call, "toByteArray")) {
                return allocate(receiver.input, call, PayloadSize.BINARY);
            }
            if (count == 0 && (Evidence.named(call, "clone") && receiver.size != PayloadSize.REFERENCES
                    || Evidence.named(call, "toArray") && receiver.size == PayloadSize.REFERENCES)) {
                return allocate(receiver.input, call, receiver.size);
            }
        }
        if (first == null || first.size == PayloadSize.BUFFER) {
            return null;
        }
        if (count == 2 && Evidence.named(call, "copyOf") && LibrarySymbols.on(call, "java.util.Arrays")
                && Nodes.unwrap(call.getArgument(1)) instanceof FieldAccessExpr field
                && field.getNameAsString().equals("length") && PayloadSize.same(call.getArgument(0), field.getScope())) {
            return allocate(first.input, call, first.size);
        }
        if (count == 1 && first.size == PayloadSize.BINARY
                && call.getScope().map(LocalTypes::initialExpression).orElse(null) instanceof MethodCallExpr factory) {
            if (Evidence.named(call, "encodeToString", "encode") && ENCODERS.contains(factory.getNameAsString())
                    && LibrarySymbols.on(factory, "java.util.Base64")) {
                return allocate(first.input, call, PayloadSize.BASE64);
            }
            if (Evidence.named(call, "formatHex") && Evidence.named(factory, "of")
                    && LibrarySymbols.on(factory, "java.util.HexFormat")) {
                return allocate(first.input, call, PayloadSize.HEX);
            }
        }
        return null;
    }
}
