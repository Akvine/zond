package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import ru.akvine.zond.rules.support.Nodes;

/**
 * Вход в метод в терминах его параметров. В ключе нет узлов из вызывающего метода, имён его
 * локальных переменных и причин вывода. Два вызова с одинаковыми фактами используют одну сводку.
 */
record CallContext(
        Map<Integer, String> runtimeTypes,
        Map<Integer, FlowValue> parameters,
        Map<String, FlowValue> fields,
        Map<String, FlowState.Fact> facts,
        List<Relation> relations,
        SmtPath path,
        HeapState.Slice objects) {
    private static final List<String> OBSERVATIONS = List.of(".length", ".length()", ".size()", ".isEmpty()", ".isPresent()");
    private static final int MAX_RELATED_ARGUMENTS = 8;
    private static final String THIS = "this.";

    public record Relation(String left, Operator operator, String right) {}

    private record Symbol(String actual, String formal) {}

    public static CallContext capture(
            MethodCallExpr call,
            MethodDeclaration target,
            List<FlowValue> arguments,
            FlowState state,
            Function<Expression, SmtFormula.Term> expression) {
        Map<Integer, String> runtimeTypes = new HashMap<>();
        Map<Integer, FlowValue> parameters = new HashMap<>();
        Map<String, FlowValue> fields = new HashMap<>();
        Map<String, FlowState.Fact> facts = new HashMap<>();
        List<Relation> relations = new ArrayList<>();
        Map<SmtFormula.Term, SmtFormula.Term> bindings = new HashMap<>();
        Map<String, String> objects = new LinkedHashMap<>();
        if (sameReceiver(call, target)) {
            state.copyFieldFacts(target, fields, facts);
        } else if (!target.isStatic()
                && call.getScope().isPresent()
                && call.getArguments().stream().map(Nodes::unwrap).allMatch(a -> a.isLiteralExpr() || a.isNameExpr())) {
            String receiver = FlowInterpreter.heapName(call.getScope().get(), state);
            if (receiver != null) {
                state.heap.snapshot(receiver).forEach((key, value) -> fields.put(THIS + key, value));
            }
        }
        // Аргументы вычисляются слева направо. После f(i, ++i) прежнее i не связано с текущим.
        boolean stable = true;
        List<Symbol> symbols = new ArrayList<>();
        for (int i = arguments.size() - 1; i >= 0; i--) {
            Parameter formal = target.getParameter(i);
            FlowValue value = parameter(arguments.get(i), formal, i);
            if (value != null) {
                parameters.put(i, value);
            }

            Expression actual = Nodes.unwrap(call.getArgument(i));
            String symbol = FlowInterpreter.symbol(actual, state);
            String name = formal.getNameAsString();
            if (formal.getType().isClassOrInterfaceType()
                    && formal.getType().asClassOrInterfaceType().getNameAsString().equals("String")) {
                FlowValue length = StringIndexBounds.literalLength(arguments.get(i));
                if (length != null) {
                    facts.put(name + ".length()", new FlowState.Fact(length, Set.of(name)));
                }
            }
            if (stable && !formal.getType().isPrimitiveType()) {
                String type = actual.isObjectCreationExpr()
                                && actual.asObjectCreationExpr()
                                        .getAnonymousClassBody()
                                        .isEmpty()
                        ? actual.asObjectCreationExpr().getType().getNameAsString()
                        : symbol == null ? null : state.heap.runtimeType(symbol);
                if (type != null) {
                    runtimeTypes.put(i, type);
                }
                String object = FlowInterpreter.heapName(actual, state);
                if (object != null) {
                    objects.put(name, object);
                }
            }
            Boolean present = FlowInterpreter.optionalFactory(actual, state);
            if (present != null) {
                facts.put(name + ".isPresent()", flag(name, present));
                facts.put(name + ".isEmpty()", flag(name, !present));
                parameters.put(i, FlowValue.parameter(i).withNullness(FlowValue.Nullness.NOT_NULL, "", null));
            }
            SmtFormula.Term term = stable
                            && i < MAX_RELATED_ARGUMENTS
                            && arguments.get(i).numeric()
                            && formal.getType().isPrimitiveType()
                            && SmtFormula.INTEGRAL.contains(formal.getType().asString())
                    ? expression.apply(actual)
                    : null;
            if (term != null && !(term instanceof SmtFormula.Literal)) {
                boolean wide = arguments.get(i).range().wide();
                if (wide == "long".equals(formal.getType().asString())) {
                    SmtFormula.Kind kind = wide ? SmtFormula.Kind.LONG : SmtFormula.Kind.INT;
                    bindings.put(term, new SmtFormula.Input(name, kind));
                }
            }
            if (stable && symbol != null) {
                if (i < MAX_RELATED_ARGUMENTS && formal.getType().isArrayType()) {
                    symbols.add(new Symbol(symbol + ".length", name + ".length"));
                    bindings.put(
                            new SmtFormula.Input(symbol, SmtFormula.Kind.LENGTH),
                            new SmtFormula.Input(name, SmtFormula.Kind.LENGTH));
                }
                if (formal.getType().isPrimitiveType()
                        && arguments.get(i).numeric()
                        && i < MAX_RELATED_ARGUMENTS
                        && !"double".equals(formal.getType().asString())
                        && !"float".equals(formal.getType().asString())) {
                    symbols.add(new Symbol(symbol, name));
                } else if (!formal.getType().isPrimitiveType()) {
                    copyObservations(state, facts, actual, symbol, name);
                }
            }
            stable &= actual.isLiteralExpr()
                    || symbol != null
                    || term != null
                            && !actual.isMethodCallExpr()
                            && actual.findFirst(MethodCallExpr.class).isEmpty();
        }
        for (int i = 0; i < symbols.size(); i++) {
            Symbol a = symbols.get(i);
            for (int j = i + 1; j < symbols.size(); j++) {
                Symbol b = symbols.get(j);
                Operator op = state.paths.comparison(a.actual, b.actual);
                if (op != null) {
                    relations.add(new Relation(a.formal, op, b.formal));
                }
            }
        }
        return new CallContext(
                Map.copyOf(runtimeTypes),
                Map.copyOf(parameters),
                Map.copyOf(fields),
                Map.copyOf(facts),
                List.copyOf(relations),
                SymbolicSummary.project(state.smt, bindings),
                state.heap.capture(objects, state.versions, bindings));
    }

    private static boolean sameReceiver(MethodCallExpr call, MethodDeclaration target) {
        if (target.isStatic()
                || call.getScope()
                        .filter(scope -> !scope.isThisExpr()
                                || scope.asThisExpr().getTypeName().isPresent())
                        .isPresent()) {
            return false;
        }
        return call.findAncestor(TypeDeclaration.class)
                .filter(type ->
                        type == target.findAncestor(TypeDeclaration.class).orElse(null))
                .isPresent();
    }

    private static FlowState.Fact flag(String name, boolean value) {
        return new FlowState.Fact(FlowValue.number(IntegralRange.constant(value ? 1 : 0, false)), Set.of(name));
    }

    private static void copyObservations(
            FlowState state, Map<String, FlowState.Fact> facts, Expression actual, String symbol, String name) {
        for (String suffix : OBSERVATIONS) {
            FlowValue fact = state.fact(symbol + suffix);
            if (fact == null && symbol.startsWith(THIS)) {
                fact = state.fact(actual + suffix);
            }
            if (fact != null && fact.numeric()) {
                facts.put(name + suffix, new FlowState.Fact(plain(fact), Set.of(name)));
            }
        }
    }

    private static FlowValue parameter(FlowValue actual, Parameter formal, int index) {
        if (formal.getType().isPrimitiveType()) {
            String type = formal.getType().asString();
            if (FloatingValue.supports(type)) {
                FloatingValue fp = FloatingValue.convert(actual, "float".equals(type));
                return fp.known() ? FlowValue.floating(fp) : null;
            }
            if (!actual.numeric()) {
                return null;
            }
            IntegralRange converted = actual.range().cast(type);
            return converted.equals(IntegralRange.type(type)) ? null : FlowValue.number(converted);
        }
        if (actual.nullness() == FlowValue.Nullness.UNKNOWN) {
            return null;
        }
        return new FlowValue(actual.nullness(), null, index, actual.length(), "значение аргумента", null);
    }

    public static FlowValue plain(FlowValue value) {
        return new FlowValue(value.nullness(), value.range(), FlowValue.NO_PARAM, value.length(), "", null, value.fp());
    }

    public boolean empty() {
        return runtimeTypes.isEmpty()
                && parameters.isEmpty()
                && fields.isEmpty()
                && facts.isEmpty()
                && relations.isEmpty()
                && path.facts().isEmpty()
                && objects.empty();
    }

    public void apply(FlowState state) {
        state.smt = path;
        state.heap.seed(objects);
        fields.forEach((key, value) -> {
            if (state.has(key)) {
                state.assign(key, value);
            }
        });
        facts.forEach((key, fact) -> state.learn(key, fact.value(), fact.names()));
        for (Relation relation : relations) {
            state.paths.assume(relation.left, relation.operator, relation.right);
        }
        state.propagateBounds();
    }
}
