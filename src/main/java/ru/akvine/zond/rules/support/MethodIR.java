package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import java.util.Map.Entry;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.rules.support.ControlFlow.Block;

/** Представление графа для обратных срезов и распространения конечных множеств фактов.
 * Одинаковые выражения на разных строках имеют разные идентификаторы. */
public final class MethodIR {
    private static final DataKey<MethodIR> KEY = new DataKey<>() {};

    public record Instruction(
            int index, Block block, Set<String> definitions, Set<String> uses, List<MethodCallExpr> calls) {
        public Node node() {
            return block.node();
        }
    }

    public record Phi(Set<Block> inputs) {
        public Block unique() {
            return inputs.size() == 1 ? inputs.iterator().next() : null;
        }
    }

    private record Query(Block use, String variable) {}

    private final ControlFlow graph;
    private final BlockStmt body;
    private final Map<Block, Instruction> instructions = new IdentityHashMap<>();
    private final Map<Query, Phi> incoming = new ConcurrentHashMap<>();
    private final Map<Block, Integer> predicates = new IdentityHashMap<>();

    public static MethodIR of(BlockStmt body) {
        synchronized (body) {
            if (!body.containsData(KEY)) {
                body.setData(KEY, new MethodIR(body));
            }
            return body.getData(KEY);
        }
    }

    private MethodIR(BlockStmt body) {
        this.body = body;
        graph = new ControlFlow(body);
        if (!graph.complete()) {
            AnalysisRun.limit(body, "Размер графа управления");
            return;
        }
        ArrayDeque<Block> pending = new ArrayDeque<Block>();
        pending.add(graph.entry());
        while (!pending.isEmpty()) {
            Block b = pending.removeFirst();
            if (instructions.containsKey(b)) {
                continue;
            }
            HashSet<String> writes = new HashSet<String>();
            HashSet<String> reads = new HashSet<String>();
            ArrayList<MethodCallExpr> calls = new ArrayList<MethodCallExpr>();
            if (b.node() != null) {
                b.node().walk(n -> {
                    if (n instanceof NameExpr name) {
                        reads.add(name.getNameAsString());
                    }
                    if (n instanceof VariableDeclarator v) {
                        writes.add(v.getNameAsString());
                    }
                    if (n instanceof AssignExpr a && Nodes.unwrap(a.getTarget()) instanceof NameExpr name) {
                        writes.add(name.getNameAsString());
                    }
                    if (n instanceof UnaryExpr u
                            && Nodes.unwrap(u.getExpression()) instanceof NameExpr name
                            && (u.isPostfix()
                                    || u.getOperator() == UnaryExpr.Operator.PREFIX_DECREMENT
                                    || u.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT)) {
                        writes.add(name.getNameAsString());
                    }
                    if (n instanceof MethodCallExpr call) {
                        calls.add(call);
                    }
                });
            }
            instructions.put(
                    b,
                    new Instruction(instructions.size(), b, Set.copyOf(writes), Set.copyOf(reads), List.copyOf(calls)));
            pending.addAll(b.next());
        }
        indexPredicates();
    }

    // Повторные if по одному неизменяемому параметру должны выбирать совместимые дуги.
    // Ограничиваем число предикатов, чтобы на больших методах не строить 2^N состояний.
    private void indexPredicates() {
        Map<String, List<Block>> tests = new TreeMap<>();
        HashSet<String> assigned = new HashSet<String>();
        for (MethodIR.Instruction instruction : instructions.values()) {
            assigned.addAll(instruction.definitions);
            if (!(instruction.node() instanceof Expression e)
                    || instruction.block.next().size() != 2
                    || !(e.getParentNode().orElse(null) instanceof IfStmt branch)
                    || branch.getCondition() != e) {
                continue;
            }
            Expression value = Nodes.unwrap(e);
            if (value instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
                value = Nodes.unwrap(u.getExpression());
            }
            if (value instanceof NameExpr name
                    && LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter) {
                tests.computeIfAbsent(name.getNameAsString(), k -> new ArrayList<>())
                        .add(instruction.block);
            }
        }
        int mask = 1;
        for (Entry<String, List<Block>> entry : tests.entrySet()) {
            if (entry.getValue().size() < 2 || assigned.contains(entry.getKey())) {
                continue;
            }
            for (Block head : entry.getValue()) {
                predicates.put(head, Nodes.unwrap((Expression) head.node()).isUnaryExpr() ? -mask : mask);
            }
            if ((mask <<= 1) >= 64) {
                break;
            }
        }
    }

    public boolean complete() {
        return graph.complete();
    }

    public Block entry() {
        return graph.entry();
    }

    public Block unique(Node site) {
        List<Block> nodes = graph.blocks(site);
        return nodes.size() == 1 && instructions.containsKey(nodes.getFirst()) ? nodes.getFirst() : null;
    }

    public boolean writes(Block block, String name) {
        return instructions.containsKey(block)
                && instructions.get(block).definitions.contains(name);
    }

    /** Существует путь, проходящий через указанные инструкции в данном порядке. */
    public boolean visitsInOrder(Node... sites) {
        if (sites.length == 0) {
            return true;
        }
        List<Block> blocks = new ArrayList<>();
        for (Node site : sites) {
            Block block = unique(site);
            if (block == null) {
                return false;
            }
            blocks.add(block);
        }
        boolean[] found = {false};
        Optional<Set<Integer>> exits = propagate(0, (instruction, position) -> {
            if (instruction.block == blocks.get(position)) {
                position++;
            }
            if (position < blocks.size()) {
                return Set.of(position);
            }
            found[0] = true;
            return Set.of();
        });
        return exits.isPresent() && found[0];
    }

    /** Поиск останавливается на последней записи каждой входящей дуги, включая обратные дуги цикла. */
    public Phi incoming(Block use, String name) {
        if (use == null || !complete()) {
            return new Phi(Set.of());
        }
        Query query = new Query(use, name);
        MethodIR.Phi known = incoming.get(query);
        if (known != null) {
            return known;
        }
        Set<Block> result = new LinkedHashSet<>(), seen = new HashSet<>();
        ArrayDeque<Block> queue = new ArrayDeque<>(use.previous());
        while (!queue.isEmpty()) {
            Block b = queue.removeFirst();
            if (!instructions.containsKey(b) || !seen.add(b)) {
                continue;
            }
            if (b == entry() || writes(b, name)) {
                result.add(b);
            } else {
                queue.addAll(b.previous());
            }
        }
        MethodIR.Phi phi = new Phi(Set.copyOf(result));
        if (incoming.size() < 1024) {
            incoming.putIfAbsent(query, phi);
        }
        return phi;
    }

    public static Expression value(Block def, String name) {
        if (def == null) {
            return null;
        }
        if (def.node() instanceof VariableDeclarationExpr vars
                && vars.getVariables().size() == 1
                && vars.getVariable(0).getNameAsString().equals(name)) {
            return vars.getVariable(0).getInitializer().map(Nodes::unwrap).orElse(null);
        }
        if (def.node() instanceof AssignExpr a
                && a.getOperator() == AssignExpr.Operator.ASSIGN
                && Nodes.unwrap(a.getTarget()) instanceof NameExpr n
                && n.getNameAsString().equals(name)) {
            return Nodes.unwrap(a.getValue());
        }
        return null;
    }

    /** Пустой Optional означает, что граф не обработан полностью. Факты на выходе включают throw и finally. */
    public <F> Optional<Set<F>> propagate(F initial, BiFunction<Instruction, F, Set<F>> transfer) {
        return propagate(initial, transfer, (condition, fact, truth) -> true);
    }

    @FunctionalInterface
    public interface BranchFilter<F> {
        public boolean feasible(Expression condition, F fact, boolean truth);
    }

    public <F> Optional<Set<F>> propagate(
            F initial, BiFunction<Instruction, F, Set<F>> transfer, BranchFilter<F> filter) {
        if (!complete()) {
            return Optional.empty();
        }
        record Step<T>(Block block, T fact, int yes, int no) {}
        HashSet<Step<F>> seen = new HashSet<Step<F>>();
        ArrayDeque<Step<F>> queue = new ArrayDeque<Step<F>>();
        queue.add(new Step<>(entry(), initial, 0, 0));
        Set<F> exits = new LinkedHashSet<>();
        while (!queue.isEmpty()) {
            Step<F> step = queue.removeFirst();
            if (!seen.add(step)) {
                continue;
            }
            if (seen.size() > 8192) {
                AnalysisRun.limit(body, "Число состояний графа управления");
                return Optional.empty();
            }
            if (step.block == graph.exit()) {
                exits.add(step.fact);
                continue;
            }
            Set<F> next = transfer.apply(instructions.get(step.block), step.fact);
            int predicate = predicates.getOrDefault(step.block, 0);
            List<Block> edges = step.block.next();
            for (int i = 0; i < edges.size(); i++) {
                int yes = step.yes, no = step.no;
                if (predicate != 0) {
                    if ((predicate > 0) == (i == 0)) {
                        yes |= Math.abs(predicate);
                    } else {
                        no |= Math.abs(predicate);
                    }
                    if ((yes & no) != 0) {
                        continue;
                    }
                }
                for (F fact : next) {
                    if (edges.size() == 2
                            && step.block.node() instanceof Expression e
                            && e.getParentNode().orElse(null) instanceof IfStmt branch
                            && branch.getCondition() == e
                            && !filter.feasible(e, fact, i == 0)) {
                        continue;
                    }
                    queue.addLast(new Step<>(edges.get(i), fact, yes, no));
                }
            }
        }
        return Optional.of(Set.copyOf(exits));
    }
}
