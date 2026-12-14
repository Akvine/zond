package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.SmtFormula.*;

import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Символьный результат выражен исключительно через версии параметров при входе в метод. */
record SymbolicSummary(List<Formal> parameters, Term value, Comparison predicate, Read read) {
    // Индекс -1 обозначает получатель вызова. Ссылок на объекты вызывающего метода в сводке нет.
    public record Read(int argument, String property, String type) {}

    public record Formal(String name, String type) {}

    static final SymbolicSummary UNKNOWN = new SymbolicSummary(List.of(), null, null, null);
    private static final int LIMIT = 32;

    public static SymbolicSummary of(CallableDeclaration<?> method, Term value, Comparison predicate) {
        if (value == null && predicate == null) {
            return UNKNOWN;
        }
        List<SymbolicSummary.Formal> parameters = method.getParameters().stream()
                .map(p -> new Formal(p.getNameAsString(), p.getType().asString()))
                .toList();
        return new SymbolicSummary(parameters, value, predicate, null);
    }

    // Единственный return без вычисления индекса или получателя с побочными эффектами.
    public static SymbolicSummary read(Expression expr, List<String> parameters, String type, FlowState state) {
        if (!INTEGRAL.contains(type)) {
            return UNKNOWN;
        }
        String owner;
        String property;
        if (expr instanceof ArrayAccessExpr access && access.getIndex().isIntegerLiteralExpr()) {
            owner = FlowInterpreter.key(access.getName(), state);
            property = "[" + access.getIndex().asIntegerLiteralExpr().asNumber().intValue() + "]";
        } else if (expr instanceof FieldAccessExpr access && !access.getScope().isThisExpr()) {
            owner = FlowInterpreter.key(access.getScope(), state);
            property = access.getNameAsString();
        } else {
            String name = FlowInterpreter.key(expr, state);
            if (name == null || !name.startsWith("this.")) {
                return UNKNOWN;
            }
            return new SymbolicSummary(List.of(), null, null, new Read(-1, name.substring(5), type));
        }
        int index = owner == null ? -1 : parameters.indexOf(owner);
        return index < 0 ? UNKNOWN : new SymbolicSummary(List.of(), null, null, new Read(index, property, type));
    }

    public SymbolicSummary instantiate(
            MethodCallExpr call, SmtFormula expressions, Map<String, String> types, FlowState state) {
        if (read != null) {
            if (call.getArguments().stream().anyMatch(a -> !a.isNameExpr() && !a.isLiteralExpr())) {
                return UNKNOWN;
            }
            Expression object = read.argument < 0 ? call.getScope().orElse(null) : call.getArgument(read.argument);
            String owner = object == null ? null : FlowInterpreter.heapName(object, state);
            if (owner == null) {
                return UNKNOWN;
            }
            Term term = state.heap.expression(owner, read.property, state.versions);
            return term == null ? UNKNOWN : new SymbolicSummary(List.of(), cast(read.type, term), null, null);
        }
        if (this == UNKNOWN || parameters.size() != call.getArguments().size()) {
            return UNKNOWN;
        }
        Map<String, Term> actuals = new HashMap<>();
        for (int i = 0; i < parameters.size(); i++) {
            Formal formal = parameters.get(i);
            Expression arg = call.getArgument(i);
            Term term = expressions.read(arg, types);
            if (!INTEGRAL.contains(formal.type) && (arg.isNameExpr() || arg.isLiteralExpr())) {
                continue;
            }
            if (term == null || !INTEGRAL.contains(formal.type)) {
                return UNKNOWN;
            }
            actuals.put(formal.name, cast(formal.type, term));
        }
        return new SymbolicSummary(List.of(), substitute(value, actuals), substitute(predicate, actuals), null);
    }

    public static Term cast(String type, Term term) {
        if (term == null || type == null || !INTEGRAL.contains(type)) {
            return null;
        }
        if (term instanceof Cast c && c.type().equals(type)) {
            return term;
        }
        if (term instanceof Input i
                && (i.kind() == Kind.INT && type.equals("int") || i.kind() == Kind.LONG && type.equals("long"))) {
            return term;
        }
        return new Cast(type, term);
    }

    public static Term substitute(Term source, Map<String, Term> inputs) {
        if (source == null) {
            return null;
        }
        Term result = replace(
                source,
                term -> term instanceof Input i && (i.kind() == Kind.INT || i.kind() == Kind.LONG)
                        ? inputs.get(i.name())
                        : null);
        return result != null && collect(result, null, LIMIT) <= LIMIT ? result : null;
    }

    private static Term replace(Term term, Function<Term, Term> mapping) {
        if (term == null || term instanceof Literal) {
            return term;
        }
        Term replacement = mapping.apply(term);
        if (replacement != null || term instanceof Input) {
            return replacement;
        }
        if (term instanceof Cast c) {
            return cast(c.type(), replace(c.value(), mapping));
        }
        if (term instanceof Select s) {
            Term left = replace(s.test().left(), mapping),
                    right = replace(s.test().right(), mapping);
            Term yes = replace(s.yes(), mapping), no = replace(s.no(), mapping);
            return left == null || right == null || yes == null || no == null
                    ? null
                    : new Select(new Comparison(left, s.test().op(), right), yes, no);
        }
        Operation op = (Operation) term;
        Term left = replace(op.left(), mapping), right = replace(op.right(), mapping);
        return left == null || right == null ? null : new Operation(left, op.op(), right);
    }

    public static Comparison substitute(Comparison test, Map<String, Term> inputs) {
        if (test == null) {
            return null;
        }
        Term left = substitute(test.left(), inputs), right = substitute(test.right(), inputs);
        return left == null || right == null ? null : new Comparison(left, test.op(), right);
    }

    public static int collect(Term term, Set<Input> inputs, int remaining) {
        if (remaining <= 0) {
            return 1;
        }
        if (term instanceof Input input && inputs != null) {
            inputs.add(input);
        }
        if (term instanceof Cast c) {
            return 1 + collect(c.value(), inputs, remaining - 1);
        }
        if (term instanceof Select s) {
            int used = 2 + collect(s.test().left(), inputs, remaining - 2);
            used += collect(s.test().right(), inputs, remaining - used);
            used += collect(s.yes(), inputs, remaining - used);
            return used + collect(s.no(), inputs, remaining - used);
        }
        if (term instanceof Operation op) {
            int used = 1 + collect(op.left(), inputs, remaining - 1);
            return used + collect(op.right(), inputs, remaining - used);
        }
        return 1;
    }

    public static Fact fact(Comparison test) {
        if (test == null) {
            return null;
        }
        Set<Input> symbols = new HashSet<>();
        int cost = 1 + collect(test.left(), symbols, LIMIT) + collect(test.right(), symbols, LIMIT);
        if (cost > LIMIT || symbols.isEmpty() || symbols.size() > 8) {
            return null;
        }
        return new Fact(test, Set.copyOf(symbols), cost, true);
    }

    // Если целое выражение передано аргументом, заменяем его одним символом.
    public static Term project(Term term, Map<Term, Term> inputs) {
        return replace(term, inputs::get);
    }

    // Частично переведённое условие использовать нельзя, включая обе альтернативы дизъюнкции.
    public static SmtPath project(SmtPath source, Map<Term, Term> substitution) {
        if (source.facts().isEmpty() || substitution.isEmpty()) {
            return SmtPath.EMPTY;
        }
        SmtPath result = SmtPath.EMPTY;
        for (Fact original : source.facts()) {
            Fact mapped = rename(original, substitution);
            if (mapped != null) {
                result = result.assume(mapped);
            }
        }
        return result;
    }

    private static Fact rename(Fact fact, Map<Term, Term> inputs) {
        if (fact.condition() instanceof Comparison c) {
            Term l = project(c.left(), inputs), r = project(c.right(), inputs);
            return l == null || r == null ? null : fact(new Comparison(l, c.op(), r));
        }
        if (!(fact.condition() instanceof Choice choice)) {
            return null;
        }
        List<Fact> left = new ArrayList<>(), right = new ArrayList<>();
        Set<Input> symbols = new HashSet<>();
        int cost = 1;
        for (List<Fact> branch : List.of(choice.first(), choice.second())) {
            for (Fact part : branch) {
                Fact mapped = rename(part, inputs);
                if (mapped == null || (cost += mapped.cost()) > 48) {
                    return null;
                }
                symbols.addAll(mapped.inputs());
                (branch == choice.first() ? left : right).add(mapped);
            }
        }
        return new Fact(new Choice(List.copyOf(left), List.copyOf(right)), Set.copyOf(symbols), cost, true);
    }
}
