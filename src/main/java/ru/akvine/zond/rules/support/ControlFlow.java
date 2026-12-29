package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.*;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/** Граф на уровне операторов. Каждый вид выхода из try проходит свой экземпляр finally. */
public final class ControlFlow {
    public static final class Block {
        private final Node node;
        private final List<Block> next = new ArrayList<>();
        private final List<Block> previous = new ArrayList<>();

        private Block(Node node) {
            this.node = node;
        }

        public Node node() {
            return node;
        }

        public List<Block> next() {
            return next;
        }

        /** Для if первым строится переход по true. Порядок рёбер switch и циклов здесь не используется. */
        public List<Block> successors(Function<Expression, Optional<Boolean>> condition) {
            if (next.size() == 2 && node instanceof Expression test
                    && node.getParentNode().orElse(null) instanceof IfStmt branch && branch.getCondition() == test) {
                Optional<Boolean> known = condition.apply(test);
                if (known.isPresent()) {
                    return List.of(next.get(known.get() ? 0 : 1));
                }
            }
            return next;
        }

        public List<Block> previous() {
            return previous;
        }

        private Block to(Block destination) {
            next.add(destination);
            destination.previous.add(this);
            return this;
        }
    }

    private record Targets(Block done, Block thrown, Block stop, Block repeat) {
        public Targets loop(Block end, Block head) {
            return new Targets(done, thrown, end, head);
        }
    }

    private final Map<Node, List<Block>> byNode = new IdentityHashMap<>();
    private final Block exit = new Block(null);
    private final Block entry = new Block(null);
    private boolean complete = true;
    private int size;

    public ControlFlow(BlockStmt body) {
        entry.to(build(body, exit, new Targets(exit, exit, exit, exit)));
    }

    public Block entry() {
        return entry;
    }

    public Block exit() {
        return exit;
    }

    public boolean complete() {
        return complete;
    }

    /** Внутри finally одна строка может соответствовать нескольким вершинам. */
    public List<Block> blocks(Node node) {
        for (Node cursor = node; cursor != null; cursor = cursor.getParentNode().orElse(null)) {
            List<Block> found = byNode.get(cursor);
            if (found != null) {
                return found;
            }
        }
        return List.of();
    }

    private Block block(Node node) {
        Block block = new Block(node);
        byNode.computeIfAbsent(node, ignored -> new ArrayList<>()).add(block);
        size++;
        return block;
    }

    private Block chain(List<? extends Node> nodes, Block next, Targets targets) {
        for (int i = nodes.size() - 1; i >= 0 && complete; i--) {
            Node n = nodes.get(i);
            next = n instanceof Statement s ? build(s, next, targets) : block(n).to(next);
        }
        return next;
    }

    private Block build(Statement stmt, Block next, Targets targets) {
        if (!complete || size > 2000) {
            complete = false;
            return next;
        }
        if (stmt instanceof BlockStmt body) {
            return chain(body.getStatements(), next, targets);
        }
        if (stmt instanceof IfStmt branch) {
            Block head = block(branch.getCondition());
            Boolean constant = ConstantValues.condition(branch.getCondition()).orElse(null);
            if (!Boolean.FALSE.equals(constant)) {
                head.to(build(branch.getThenStmt(), next, targets));
            }
            if (!Boolean.TRUE.equals(constant)) {
                head.to(branch.getElseStmt().map(s -> build(s, next, targets)).orElse(next));
            }
            return head;
        }
        if (stmt instanceof ReturnStmt) {
            return block(stmt).to(targets.done);
        }
        if (stmt instanceof ThrowStmt) {
            return block(stmt).to(targets.thrown);
        }
        if (stmt instanceof BreakStmt b) {
            if (b.getLabel().isPresent()) {
                complete = false;
            }
            return block(stmt).to(targets.stop);
        }
        if (stmt instanceof ContinueStmt c) {
            if (c.getLabel().isPresent()) {
                complete = false;
            }
            return block(stmt).to(targets.repeat);
        }
        if (stmt instanceof WhileStmt loop) {
            Block head = block(loop.getCondition());
            Boolean condition = ConstantValues.condition(loop.getCondition()).orElse(null);
            if (!Boolean.FALSE.equals(condition)) {
                head.to(build(loop.getBody(), head, targets.loop(next, head)));
            }
            if (!Boolean.TRUE.equals(condition)) {
                head.to(next);
            }
            return head;
        }
        if (stmt instanceof DoStmt loop) {
            Block head = block(loop.getCondition());
            Block body = build(loop.getBody(), head, targets.loop(next, head));
            Boolean condition = ConstantValues.condition(loop.getCondition()).orElse(null);
            if (!Boolean.FALSE.equals(condition)) {
                head.to(body);
            }
            if (!Boolean.TRUE.equals(condition)) {
                head.to(next);
            }
            return body;
        }
        if (stmt instanceof ForStmt loop) {
            Block head = loop.getCompare().map(this::block).orElseGet(() -> new Block(null));
            Boolean condition = loop.getCompare().flatMap(ConstantValues::condition).orElse(null);
            if (!Boolean.FALSE.equals(condition)) {
                Block update = chain(loop.getUpdate(), head, targets);
                head.to(build(loop.getBody(), update, targets.loop(next, update)));
            }
            if (loop.getCompare().isPresent() && !Boolean.TRUE.equals(condition)) {
                head.to(next);
            }
            return chain(loop.getInitialization(), head, targets);
        }
        if (stmt instanceof ForEachStmt loop) {
            Block head = new Block(null);
            head.to(next).to(block(loop.getVariable()).to(build(loop.getBody(), head, targets.loop(next, head))));
            return block(loop.getIterable()).to(head);
        }
        if (stmt instanceof SwitchStmt selection) {
            Block head = block(selection.getSelector());
            Optional<List<SwitchEntry>> selected = ConstantValues.liveEntries(selection);
            if (selected.isPresent()) {
                Block start = next;
                for (int i = selected.get().size() - 1; i >= 0; i--) {
                    start = chain(selected.get().get(i).getStatements(), start, targets.loop(next, targets.repeat));
                }
                return head.to(start);
            }
            Block fallThrough = next;
            boolean hasDefault = false;
            for (int i = selection.getEntries().size() - 1; i >= 0; i--) {
                SwitchEntry e = selection.getEntry(i);
                hasDefault |= e.getLabels().isEmpty();
                Block after = e.getType() == SwitchEntry.Type.STATEMENT_GROUP ? fallThrough : next;
                fallThrough = chain(e.getStatements(), after, targets.loop(next, targets.repeat));
                head.to(fallThrough);
            }
            return hasDefault ? head : head.to(next);
        }
        if (stmt instanceof SynchronizedStmt sync) {
            return block(sync.getExpression()).to(build(sync.getBody(), next, targets));
        }
        if (stmt instanceof LabeledStmt labeled) {
            return build(labeled.getStatement(), next, targets);
        }
        if (stmt instanceof TryStmt t) {
            Map<Block, Block> routes = new IdentityHashMap<>();
            UnaryOperator<Block> through = b -> routes.computeIfAbsent(b, dest -> t.getFinallyBlock()
                    .map(f -> build(f, dest, targets))
                    .orElse(dest));
            Block after = through.apply(next);
            Targets out = new Targets(
                    through.apply(targets.done),
                    through.apply(targets.thrown),
                    through.apply(targets.stop),
                    through.apply(targets.repeat));
            Block handler = out.thrown;
            if (!t.getCatchClauses().isEmpty()) {
                handler = new Block(null);
                for (CatchClause c : t.getCatchClauses()) {
                    handler.to(block(c.getParameter()).to(build(c.getBody(), after, out)));
                }
            }
            Block start = build(t.getTryBlock(), after, new Targets(out.done, handler, out.stop, out.repeat));
            // Вызов внутри try может передать управление обработчику до первого присваивания.
            if (!t.getCatchClauses().isEmpty()
                    && !t.getTryBlock()
                            .findAll(com.github.javaparser.ast.expr.MethodCallExpr.class)
                            .isEmpty()) {
                start = new Block(null).to(start).to(handler);
            }
            return chain(t.getResources(), start, targets);
        }
        return block(stmt instanceof ExpressionStmt e ? e.getExpression() : stmt)
                .to(next);
    }
}
