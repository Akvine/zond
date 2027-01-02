package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.SmtFormula.*;

import com.microsoft.z3.BitVecExpr;
import com.microsoft.z3.BitVecNum;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Model;
import com.microsoft.z3.Params;
import com.microsoft.z3.Solver;
import com.microsoft.z3.Status;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/** Знаковые битовые векторы JVM. Нативные объекты существуют только в пределах одного анализа. */
final class Z3Backend implements SmtBackend {
    private final SmtOptions options;
    private final Context ctx = new Context();
    private final BiFunction<Solver, BoolExpr[], Status> checkAssumptions;
    private Solver shared;
    private int refinements;
    private int timeout;
    private boolean incomplete;
    private boolean interrupted;
    private int coreSize;

    public int coreSize() {
        return coreSize;
    }
    // Выражения живут только в том Context, где получены. На диске остаются лишь ответы на полные запросы.
    private record Lemma(Set<BoolExpr> premises, BoolExpr consequence) {}

    private final List<Lemma> lemmas = new ArrayList<>();
    private int reused;

    public int interpolants() {
        return lemmas.size();
    }

    public int reused() {
        return reused;
    }

    private final java.util.Set<Fact> refined = new java.util.HashSet<>();

    public boolean incomplete() {
        return incomplete;
    }

    public boolean interrupted() {
        return interrupted;
    }

    public void timeout(int allowance) {
        timeout = Math.min(options.timeoutMs(), Math.max(1, allowance));
    }

    public int refinements() {
        return refinements;
    }

    public Z3Backend(SmtOptions options) {
        this(options, Solver::check);
    }

    public Z3Backend(SmtOptions options, BiFunction<Solver, BoolExpr[], Status> checkAssumptions) {
        this.checkAssumptions = checkAssumptions;
        this.options = options;
        timeout = options.timeoutMs();
    }

    public TheoryProbe probe() {
        return new TheoryProbe(ctx, timeout);
    }

    private Solver solver() {
        return ctx.mkSolver("QF_BV");
    }

    @Override
    public Proof classify(Query query) {
        incomplete = false;
        interrupted = false;
        coreSize = 0;
        Encoding encoding = new Encoding();
        List<BoolExpr> common = new ArrayList<>();
        query.domains().entrySet().stream()
                .sorted(Map.Entry.comparingByKey(
                        java.util.Comparator.comparing(Input::name).thenComparing(Input::kind)))
                .forEach(entry -> common.add(encoding.domain(entry.getKey(), entry.getValue())));
        // Дешёвое приближение содержит диапазоны и ближайшие условия. Отложенные
        // ограничения добавляются по контрпримеру отдельно для каждой полярности.
        for (Fact fact : query.path()) {
            BoolExpr clause = encoding.condition(fact.condition());
            if (fact.cost() > 5) {
                clause = (BoolExpr) clause.simplify();
            }
            if (clause.isTrue()) {
                continue;
            }
            encoding.sources.put(clause, fact);
            if (query.path().size() > 1
                    && !refined.contains(fact)
                    && (fact.complex() || java.util.Collections.disjoint(fact.inputs(), inputs(query.goal())))) {
                encoding.deferred.add(clause);
            } else {
                encoding.active.add(clause);
            }
        }
        HashSet<BoolExpr> path = new HashSet<>(common);
        path.addAll(encoding.defined);
        path.addAll(encoding.active);
        path.addAll(encoding.deferred);
        path.removeIf(BoolExpr::isTrue);
        encoding.premises = Set.copyOf(path);
        encoding.locals = new HashSet<>(encoding.variables.values());
        for (Input input : inputs(query.goal())) {
            encoding.locals.remove(encoding.variables.get(input));
        }
        for (Z3Backend.Lemma lemma : lemmas) {
            if (path.containsAll(lemma.premises)) {
                common.add(lemma.consequence);
                reused++;
                break;
            }
        }
        BoolExpr goal = encoding.condition(query.goal());
        common.addAll(encoding.defined);
        BoolExpr[] assumptions = common.toArray(BoolExpr[]::new);
        Answer yes;
        Answer no;
        if (options.incremental()) {
            if (shared == null) {
                shared = solver();
            }
            shared.push();
            try {
                shared.add(assumptions);
                yes = encoding.check(shared, goal);
                if (yes.status == Status.UNKNOWN) {
                    return Proof.UNKNOWN;
                }
                no = encoding.check(shared, ctx.mkNot(goal));
            } finally {
                if (!incomplete) {
                    shared.pop();
                }
            }
        } else {
            yes = encoding.fresh(assumptions, goal);
            if (yes.status == Status.UNKNOWN) {
                return Proof.UNKNOWN;
            }
            no = encoding.fresh(assumptions, ctx.mkNot(goal));
        }
        return switch (verdict(yes.status, no.status)) {
            case ALWAYS -> new Proof(Verdict.ALWAYS, yes.values);
            case NEVER -> new Proof(Verdict.NEVER, no.values);
            case UNKNOWN -> Proof.UNKNOWN;
        };
    }

    // UNSAT в обе стороны означает противоречивый вход. Тайм-аут даёт UNKNOWN.
    public static Verdict verdict(Status yes, Status no) {
        if (yes == Status.SATISFIABLE && no == Status.UNSATISFIABLE) {
            return Verdict.ALWAYS;
        }
        if (no == Status.SATISFIABLE && yes == Status.UNSATISFIABLE) {
            return Verdict.NEVER;
        }
        return Verdict.UNKNOWN;
    }

    @Override
    public void close() {
        ctx.close();
    }

    private static java.util.Set<Input> inputs(Condition goal) {
        HashSet<Input> result = new java.util.HashSet<Input>();
        if (goal instanceof Comparison c) {
            SymbolicSummary.collect(c.left(), result, 512);
            SymbolicSummary.collect(c.right(), result, 512);
        } else if (goal instanceof InBounds bounds) {
            SymbolicSummary.collect(bounds.index(), result, 512);
            SymbolicSummary.collect(bounds.length(), result, 512);
        } else if (goal instanceof Choice choice) {
            for (List<Fact> facts : List.of(choice.first(), choice.second())) {
                for (Fact fact : facts) {
                    result.addAll(fact.inputs());
                }
            }
        }
        return result;
    }

    private record Answer(Status status, Map<String, String> values) {}

    private final class Encoding {
        private final Map<Input, BitVecExpr> variables = new HashMap<>();
        private final List<BoolExpr> defined = new ArrayList<>();
        private final List<BoolExpr> deferred = new ArrayList<>();
        private final List<BoolExpr> active = new ArrayList<>();
        private final Map<BoolExpr, Fact> sources = new HashMap<>();
        private Set<BoolExpr> premises;
        private Set<BitVecExpr> locals;

        private Answer unverified() {
            incomplete = true;
            return new Answer(Status.UNKNOWN, Map.of());
        }

        public Answer fresh(BoolExpr[] common, BoolExpr goal) {
            Solver local = solver();
            local.add(common);
            return check(local, goal);
        }

        public Answer check(Solver solver, BoolExpr goal) {
            long start = System.nanoTime();
            solver.push();
            try {
                solver.add(new BoolExpr[] {goal});
                ArrayList<BoolExpr> pending = new ArrayList<>(deferred);
                ArrayList<BoolExpr> required = new ArrayList<>(active);
                for (int pass = 0; pass <= 3; pass++) {
                    long elapsed = (System.nanoTime() - start) / 1_000_000L;
                    if (elapsed >= timeout) {
                        interrupted = true;
                        return unverified();
                    }
                    Params parameters = ctx.mkParams();
                    parameters.add("timeout", timeout - (int) elapsed);
                    solver.setParameters(parameters);
                    Status status = checkAssumptions.apply(solver, required.toArray(BoolExpr[]::new));
                    if (status == Status.UNSATISFIABLE && !required.isEmpty()) {
                        // Ядро ранжирует условия будущих запросов. Оно зависит от доменов и цели.
                        for (BoolExpr item : solver.getUnsatCore()) {
                            Fact source = sources.get(item);
                            if (source == null) {
                                continue;
                            }
                            coreSize++;
                            if (refined.size() < 512) {
                                refined.add(source);
                            }
                        }
                        if (!locals.isEmpty()
                                && lemmas.size() < 64
                                && lemmas.stream().noneMatch(l -> l.premises.equals(premises))) {
                            BoolExpr projected = BitVectorProjection.interpolate(ctx, premises, locals);
                            if (projected != null) {
                                lemmas.add(new Lemma(premises, projected));
                            }
                        }
                    }
                    if (status == Status.UNKNOWN) {
                        incomplete = true;
                        interrupted = true;
                    }
                    if (status != Status.SATISFIABLE) {
                        return new Answer(status, Map.of());
                    }
                    Model model = solver.getModel();
                    List<BoolExpr> violated = pending.stream()
                            .filter(f -> !model.eval(f, true).isTrue())
                            .toList();
                    if (violated.isEmpty()) {
                        for (BoolExpr clause : required) {
                            if (!model.eval(clause, true).isTrue()) {
                                return unverified();
                            }
                        }
                        // SAT принимаем после подстановки модели во все утверждения исходного
                        // запроса.
                        for (BoolExpr clause : solver.getAssertions()) {
                            if (!model.eval(clause, true).isTrue()) {
                                return unverified();
                            }
                        }
                        return new Answer(status, options.counterexamples() ? example(model) : Map.of());
                    }
                    // При последующих проверках того же ограничения сразу включаем его в
                    // абстракцию.
                    if (refined.size() < 512) {
                        violated.forEach(v -> refined.add(sources.get(v)));
                    }
                    List<BoolExpr> refine = pass < 2 ? violated : List.copyOf(pending);
                    required.addAll(refine);
                    pending.removeAll(refine);
                    refinements++;
                }
                return unverified();
            } finally {
                if (incomplete) {
                    // После тайм-аута Z3 может десятки секунд восстанавливать предыдущий
                    // уровень. UNKNOWN завершает весь запрос. Оба уровня принадлежат
                    // только ему, поэтому освобождаем их вместе, сохраняя общий Context.
                    solver.reset();
                } else {
                    solver.pop();
                }
            }
        }

        public Map<String, String> example(Model model) {
            Map<String, String> values = new HashMap<>();
            variables.forEach((input, variable) -> {
                BigInteger number = ((BitVecNum) model.eval(variable, true)).getBigInteger();
                long value = input.kind() == Kind.LONG ? number.longValue() : number.intValue();
                String key = input.name() + (input.kind() == Kind.LENGTH ? ".length" : "");
                String text =
                        switch (input.kind()) {
                            case NULLNESS -> value == 1 ? "null" : "не null";
                            case FLAG -> Boolean.toString(value == 1);
                            default -> Long.toString(value);
                        };
                values.put(key, text);
            });
            return Map.copyOf(values);
        }

        public BoolExpr domain(Input input, IntegralRange domain) {
            int bits = input.kind() == Kind.LONG ? 64 : 32;
            BitVecExpr v = ctx.mkBVConst("v" + variables.size(), bits);
            variables.put(input, v);
            if (domain.equals(IntegralRange.full(bits == 64))) {
                return ctx.mkTrue();
            }
            List<BoolExpr> alternatives = new ArrayList<>();
            for (IntegralRange.Span span : domain.spans()) {
                BitVecExpr low = ctx.mkBV(span.low(), bits);
                alternatives.add(
                        span.low() == span.high()
                                ? ctx.mkEq(v, low)
                                : ctx.mkAnd(ctx.mkBVSGE(v, low), ctx.mkBVSLE(v, ctx.mkBV(span.high(), bits))));
            }
            return ctx.mkOr(alternatives.toArray(BoolExpr[]::new));
        }

        public BoolExpr conjunction(List<Fact> facts) {
            int start = defined.size();
            List<BoolExpr> clauses = new ArrayList<>();
            for (Fact fact : facts) {
                clauses.add(condition(fact.condition()));
            }
            // Ограничение на делитель действует только на пути, где деление выполнялось.
            clauses.addAll(defined.subList(start, defined.size()));
            defined.subList(start, defined.size()).clear();
            return ctx.mkAnd(clauses.toArray(BoolExpr[]::new));
        }

        public BoolExpr condition(Condition condition) {
            if (condition instanceof Choice choice) {
                return ctx.mkOr(conjunction(choice.first()), conjunction(choice.second()));
            }
            if (condition instanceof InBounds bounds) {
                return ctx.mkBVULT(term(bounds.index()), term(bounds.length()));
            }
            Comparison test = (Comparison) condition;
            BitVecExpr a = term(test.left()), b = term(test.right());
            int bits = Math.max(a.getSortSize(), b.getSortSize());
            a = resize(a, bits);
            b = resize(b, bits);
            return switch (test.op()) {
                case EQUALS -> ctx.mkEq(a, b);
                case NOT_EQUALS -> ctx.mkNot(ctx.mkEq(a, b));
                case LESS -> ctx.mkBVSLT(a, b);
                case LESS_EQUALS -> ctx.mkBVSLE(a, b);
                case GREATER -> ctx.mkBVSGT(a, b);
                case GREATER_EQUALS -> ctx.mkBVSGE(a, b);
                default -> throw new IllegalArgumentException(test.op().name());
            };
        }

        public BitVecExpr resize(BitVecExpr v, int width) {
            int delta = width - v.getSortSize();
            if (delta == 0) {
                return v;
            }
            return delta > 0 ? ctx.mkSignExt(delta, v) : ctx.mkExtract(width - 1, 0, v);
        }

        // Ветвь с делением требует ненулевой делитель только при выборе этой ветви.
        private BitVecExpr guarded(Term term, BoolExpr guard) {
            int start = defined.size();
            BitVecExpr value = term(term);
            for (int i = start; i < defined.size(); i++) {
                defined.set(i, ctx.mkImplies(guard, defined.get(i)));
            }
            return value;
        }

        public BitVecExpr term(Term term) {
            if (term instanceof Input input) {
                if (input.kind() == Kind.LENGTH) {
                    BitVecExpr nullness = variables.get(new Input(input.name(), Kind.NULLNESS));
                    if (nullness != null) {
                        // Ограничение относится только к той ветке, в которой вычисляется length.
                        defined.add(ctx.mkEq(nullness, ctx.mkBV(0, 32)));
                    }
                }
                return variables.get(input);
            }
            if (term instanceof Literal n) {
                return ctx.mkBV(n.value(), n.wide() ? 64 : 32);
            }
            if (term instanceof Cast cast) {
                BitVecExpr value = term(cast.value());
                return switch (cast.type()) {
                    case "byte" -> resize(resize(value, 8), 32);
                    case "short" -> resize(resize(value, 16), 32);
                    case "char" -> ctx.mkZeroExt(16, resize(value, 16));
                    case "int" -> resize(value, 32);
                    case "long" -> resize(value, 64);
                    default -> throw new IllegalArgumentException(cast.type());
                };
            }
            if (term instanceof Select choice) {
                BoolExpr test = condition(choice.test());
                BitVecExpr yes = guarded(choice.yes(), test);
                BitVecExpr no = guarded(choice.no(), ctx.mkNot(test));
                int width = Math.max(yes.getSortSize(), no.getSortSize());
                return (BitVecExpr) ctx.mkITE(test, resize(yes, width), resize(no, width));
            }
            Operation expr = (Operation) term;
            BitVecExpr a = term(expr.left()), b = term(expr.right());
            boolean shift =
                    switch (expr.op()) {
                        case LEFT_SHIFT, SIGNED_RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT -> true;
                        default -> false;
                    };
            int width = shift ? a.getSortSize() : Math.max(a.getSortSize(), b.getSortSize());
            a = resize(a, width);
            b = resize(b, width);
            if (shift) {
                b = ctx.mkBVAND(b, ctx.mkBV(width - 1, width));
            }
            return switch (expr.op()) {
                case PLUS -> ctx.mkBVAdd(a, b);
                case MINUS -> ctx.mkBVSub(a, b);
                case MULTIPLY -> ctx.mkBVMul(a, b);
                case DIVIDE, REMAINDER -> {
                    defined.add(ctx.mkNot(ctx.mkEq(b, ctx.mkBV(0, width))));
                    yield expr.op() == com.github.javaparser.ast.expr.BinaryExpr.Operator.DIVIDE
                            ? ctx.mkBVSDiv(a, b)
                            : ctx.mkBVSRem(a, b);
                }
                case BINARY_AND -> ctx.mkBVAND(a, b);
                case BINARY_OR -> ctx.mkBVOR(a, b);
                case XOR -> ctx.mkBVXOR(a, b);
                case LEFT_SHIFT -> ctx.mkBVSHL(a, b);
                case SIGNED_RIGHT_SHIFT -> ctx.mkBVASHR(a, b);
                case UNSIGNED_RIGHT_SHIFT -> ctx.mkBVLSHR(a, b);
                default -> throw new IllegalArgumentException(expr.op().name());
            };
        }
    }
}
