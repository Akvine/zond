package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.IntSupplier;

/** Порядок задаётся точкой передачи данных. Действия производителя после неё могут идти параллельно. */
public final class TaskHandoffs {
    private static final Set<String> QUEUES = Set.of("LinkedBlockingQueue", "ArrayBlockingQueue", "SynchronousQueue",
            "LinkedTransferQueue", "LinkedBlockingDeque", "ConcurrentLinkedQueue", "ConcurrentLinkedDeque");
    private static final Set<String> SEND = Set.of("put", "add", "offer", "transfer", "tryTransfer",
            "putFirst", "putLast", "addFirst", "addLast", "offerFirst", "offerLast", "push");
    private static final Set<String> RECEIVE = Set.of("take", "takeFirst", "takeLast", "element",
            "getFirst", "getLast", "remove", "removeFirst", "removeLast", "pop");
    private static final Set<String> NAMES = Set.of("countDown", "await", "release", "acquire", "acquireUninterruptibly",
            "exchange", "reset", "addAll");

    public record Receipt(int event, Map<Integer, Boolean> path, TaskWaitRegion region) {
        public static Receipt of(int event, Map<Integer, Boolean> path, MethodCallExpr call) {
            return new Receipt(event, Map.copyOf(path), TaskWaitRegion.after(call));
        }
    }

    public static final class Group {
        private int required;
        private final List<Integer> publications = new ArrayList<>();
        private final List<Receipt> receipts = new ArrayList<>();
        private boolean invalid;

        public void send(int event, int expected, boolean conditional) {
            invalid |= conditional || expected < 1 || required > 0 && required != expected;
            required = expected;
            publications.add(event);
        }

        public void connect(BiConsumer<Integer, Receipt> link) {
            if (invalid || required < 1 || publications.size() != required) {
                return;
            }
            for (int release : publications) {
                for (Receipt receipt : receipts) {
                    if (release >= 0 && receipt.event >= 0) {
                        link.accept(release, receipt);
                    }
                }
            }
        }
    }

    private final Map<String, Group> groups = new HashMap<>();
    private final Map<Node, Boolean> privateQueues = new IdentityHashMap<>();

    public void connect(BiConsumer<Integer, Receipt> link) {
        groups.values().forEach(group -> group.connect(link));
    }

    public void received(String key, Receipt receipt) {
        groups.computeIfAbsent(key, ignored -> new Group()).receipts.add(receipt);
    }

    public void observe(MethodCallExpr call, Expression scope, String handle, boolean conditional,
                        Map<Integer, Boolean> path, IntSupplier step) {
        String name = call.getNameAsString();
        if (scope == null || handle == null || !NAMES.contains(name) && !SEND.contains(name) && !RECEIVE.contains(name)) {
            return;
        }
        Expression source = LocalTypes.initialExpression(scope);
        if (!(source instanceof ObjectCreationExpr)) {
            source = LocalTypes.findInitializer(scope).map(Nodes::unwrap).orElse(scope);
        }
        if (!(source instanceof ObjectCreationExpr creation)) {
            return;
        }
        String type = creation.getType().getNameAsString();
        int arguments = call.getArguments().size();
        if (QUEUES.contains(type)) {
            if (freshQueue(creation, scope)) {
                Group queue = groups.computeIfAbsent("queue:" + handle, ignored -> new Group());
                if (SEND.contains(name) && arguments >= 1) {
                    queue.send(step.getAsInt(), 1, conditional);
                } else if (RECEIVE.contains(name) && arguments == 0) {
                    queue.receipts.add(Receipt.of(step.getAsInt(), path, call));
                } else if (name.equals("addAll")) {
                    queue.invalid = true;
                }
            }
            return;
        }
        if (!Set.of("Semaphore", "CountDownLatch", "Exchanger", "CyclicBarrier").contains(type)
                || !LibraryTypes.compatible(creation.getType(), "java.util.concurrent." + type)) {
            return;
        }
        long count = initialCount(creation);
        if (type.equals("CountDownLatch") && count > 0 && arguments == 0) {
            Group latch = groups.computeIfAbsent("latch:" + handle, ignored -> new Group());
            if (name.equals("countDown")) {
                latch.send(step.getAsInt(), (int) count, conditional);
            } else if (name.equals("await")) {
                latch.receipts.add(Receipt.of(step.getAsInt(), path, call));
            }
        } else if (type.equals("Semaphore") && count == 0) {
            Group permits = groups.computeIfAbsent("permit:" + handle, ignored -> new Group());
            if (name.equals("release")) {
                permits.send(step.getAsInt(), 1, conditional || arguments != 0);
            } else if (arguments == 0 && (name.equals("acquire") || name.equals("acquireUninterruptibly"))) {
                permits.receipts.add(Receipt.of(step.getAsInt(), path, call));
            }
        } else if (type.equals("Exchanger") && name.equals("exchange")
                || type.equals("CyclicBarrier") && count > 1 && (name.equals("await") || name.equals("reset"))) {
            Group group = groups.computeIfAbsent("barrier:" + handle, ignored -> new Group());
            int parties = type.equals("Exchanger") ? 2 : (int) count;
            group.send(step.getAsInt(), parties, conditional || name.equals("reset"));
            group.receipts.add(Receipt.of(step.getAsInt(), path, call));
        }
    }

    public long initialCount(ObjectCreationExpr creation) {
        if (creation.getArguments().isEmpty()) {
            return -1;
        }
        Object value = ConstantValues.evaluate(creation.getArgument(0)).orElse(null);
        return value instanceof Number number && number.longValue() <= Integer.MAX_VALUE ? number.longValue() : -1;
    }

    public boolean freshQueue(ObjectCreationExpr creation, Expression scope) {
        String name = creation.getType().getNameAsString();
        if (!LibraryTypes.compatible(creation.getType(), "java.util.concurrent." + name)
                || !creation.getArguments().isEmpty() && !(creation.getArguments().size() == 1 && initialCount(creation) > 0)) {
            return false;
        }
        Node declared = LocalTypes.aliasRoot(scope).orElse(null);
        if (!(declared instanceof VariableDeclarator local)
                || !(local.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
            return false;
        }
        return privateQueues.computeIfAbsent(local, ignored -> confined(local));
    }

    public boolean confined(VariableDeclarator local) {
        Node body = Nodes.enclosingCallable(local).orElse(null);
        if (body == null || ConstantValues.isReassigned(local)) {
            return false;
        }
        for (NameExpr use : body.findAll(NameExpr.class)) {
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof MethodCallExpr call && call.getScope().orElse(null) == use) {
                continue;
            }
            if (parent instanceof VariableDeclarator copy && copy.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                    && !ConstantValues.isReassigned(copy)) {
                continue;
            }
            if (LocalTypes.aliasRoot(use).orElse(null) == local) {
                return false;
            }
        }
        return true;
    }
}
