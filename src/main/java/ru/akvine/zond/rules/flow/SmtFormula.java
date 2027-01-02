package ru.akvine.zond.rules.flow;

import static com.github.javaparser.ast.expr.BinaryExpr.Operator.*;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/**
 * Неизменяемые формулы без узлов JavaParser и объектов нативного решателя.
 * Входы byte, char и short уже расширены до int по правилам Java.
 */
final class SmtFormula {
    // Значения уже вычисленных вызовов и чтений из кучи. Узлы с одинаковым текстом различны.
    final Map<Expression, Term> known = new java.util.IdentityHashMap<>();

    public Term read(Expression expression, Map<String, String> types) {
        return new Reader(types).term(expression);
    }

    public enum Kind {
        INT,
        LONG,
        LENGTH,
        NULLNESS,
        FLAG
    }

    public sealed interface Term permits Input, Literal, Operation, Cast, Select {}

    public record Input(String name, Kind kind) implements Term {
        public IntegralRange domain(FlowState state) {
            FlowValue value = state.get(name);
            if (value == null) {
                return null;
            }
            return switch (kind) {
                case INT, LONG, FLAG -> value.numeric() && value.range().wide() == (kind == Kind.LONG)
                        ? value.range()
                        : null;
                case LENGTH -> {
                    FlowValue known = state.fact(name + ".length");
                    if (value.length() >= 0) {
                        yield IntegralRange.constant(value.length(), false);
                    }
                    yield known != null && known.numeric()
                            ? known.range()
                            : IntegralRange.of(0, Integer.MAX_VALUE, false);
                }
                case NULLNESS -> value.isNull()
                        ? ONE_RANGE
                        : value.isNotNull() ? ZERO_RANGE : IntegralRange.of(0, 1, false);
            };
        }
    }

    public record Literal(long value, boolean wide) implements Term {}

    public record Operation(Term left, BinaryExpr.Operator op, Term right) implements Term {}

    public record Cast(String type, Term value) implements Term {}

    public record Select(Comparison test, Term yes, Term no) implements Term {}

    public sealed interface Condition permits Comparison, Choice, InBounds {}

    public record InBounds(Term index, Term length) implements Condition {}

    public record Comparison(Term left, BinaryExpr.Operator op, Term right) implements Condition {}
    // Дизъюнкция двух непустых наборов условий. Внутри каждого набора действует AND.
    public record Choice(List<Fact> first, List<Fact> second) implements Condition {}

    public record Fact(Condition condition, Set<Input> inputs, int cost, boolean complex) {
        public boolean mentions(String name) {
            for (Input input : inputs) {
                if (input.name.equals(name)) {
                    return true;
                }
            }
            return false;
        }
    }

    private static final Literal ZERO = new Literal(0, false);
    private static final IntegralRange ZERO_RANGE = IntegralRange.constant(0, false);
    private static final IntegralRange ONE_RANGE = IntegralRange.constant(1, false);
    static final Set<String> INTEGRAL = Set.of("byte", "short", "char", "int", "long");

    public static Fact nullCheck(String name, boolean isNull) {
        if (name == null || name.startsWith("this.")) {
            return null;
        }
        return flag(name, Kind.NULLNESS, isNull);
    }

    public static Fact flag(String name, Kind kind, boolean truth) {
        Input input = new Input(name, kind);
        return new Fact(new Comparison(input, truth ? NOT_EQUALS : EQUALS, ZERO), Set.of(input), 1, false);
    }

    public Fact comparison(BinaryExpr expr, BinaryExpr.Operator op, Map<String, String> types) {
        Reader reader = new Reader(types);
        return reader.fact(reader.term(expr.getLeft()), op, reader.term(expr.getRight()));
    }

    public Fact definition(String name, Expression expr, Map<String, String> types) {
        String type = types.get(name);
        if (name.startsWith("this.") || type == null || !INTEGRAL.contains(type)) {
            return null;
        }
        Reader reader = new Reader(types);
        Term right = reader.term(expr);
        if (right == null || reader.inputs.isEmpty() || reader.inputs.stream().anyMatch(i -> i.name.equals(name))) {
            return null;
        }
        return reader.fact(reader.input(name, type), EQUALS, new Cast(type, right));
    }

    public static Fact zero(Expression expr, Map<String, String> types) {
        return new SmtFormula().divisor(expr, types);
    }

    public Fact divisor(Expression expr, Map<String, String> types) {
        Reader reader = new Reader(types);
        return reader.fact(reader.term(expr), EQUALS, ZERO);
    }

    public Fact inBounds(Expression index, long length, String array, Map<String, String> types) {
        Reader reader = new Reader(types);
        Term position = reader.term(index);
        Term size;
        if (length >= 0) {
            size = new Literal(length, false);
        } else if (array != null && stableArray(index, array)) {
            Input input = new Input(array, Kind.LENGTH);
            reader.inputs.add(input);
            size = input;
        } else {
            return null;
        }
        // При неотрицательной длине unsigned(index) < unsigned(length) включает проверку index >=
        // 0.
        if (position == null || reader.inputs.isEmpty()) {
            return null;
        }
        return new Fact(new InBounds(position, size), Set.copyOf(reader.inputs), reader.nodes + 1, reader.complex);
    }

    private static boolean stableArray(Expression index, String array) {
        if (!array.startsWith("this.")) {
            return true;
        }
        return index.getParentNode().orElse(null) instanceof ArrayAccessExpr access
                && array.equals(arrayKey(access.getName()));
    }

    /**
     * Длина привязана к ссылке на массив. У параметра и одноимённого поля разные ключи
     * в FlowState. Поле можно связывать между чтениями только у своего объекта и при
     * неизменяемой ссылке. Изменение элементов массива его длину не меняет.
     */
    public static String arrayKey(Expression expression) {
        Expression array = Nodes.unwrap(expression);
        if (!(array instanceof NameExpr)
                && !(array instanceof FieldAccessExpr access
                        && access.getScope() instanceof ThisExpr receiver
                        && receiver.getTypeName().isEmpty())) {
            return null;
        }
        Node declaration = LocalTypes.findDeclaration(array).orElse(null);
        if (declaration instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            if (!variable.getType().isArrayType()
                    || !field.isFinal()
                    || field.isVolatile()
                    || !(field.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                    || Nodes.enclosingCallable(array).flatMap(Node::getParentNode).orElse(null) != owner) {
                return null;
            }
            return "this." + variable.getNameAsString();
        }
        if (declaration instanceof Parameter component
                && component.getParentNode().orElse(null) instanceof RecordDeclaration record) {
            return (component.isVarArgs() || component.getType().isArrayType())
                    && Nodes.enclosingCallable(array).flatMap(Node::getParentNode).orElse(null) == record
                    ? "this." + component.getNameAsString() : null;
        }
        if (declaration == null || !(array instanceof NameExpr name)) {
            return null;
        }
        if (declaration instanceof Parameter parameter && (parameter.getType().isArrayType() || parameter.isVarArgs())
                || declaration instanceof VariableDeclarator variable && variable.getType().isArrayType()
                || LocalTypes.typeOf(array).filter(type -> type.endsWith("[]")).isPresent()) {
            return name.getNameAsString();
        }
        return null;
    }

    private final class Reader {
        private final Map<String, String> types;
        private final Set<Input> inputs = new HashSet<>();
        private int nodes;
        private boolean complex;

        public Reader(Map<String, String> types) {
            this.types = types;
        }

        public Fact fact(Term left, BinaryExpr.Operator op, Term right) {
            if (left == null || right == null || inputs.isEmpty() || inputs.size() > 8) {
                return null;
            }
            return new Fact(new Comparison(left, op, right), Set.copyOf(inputs), nodes + 1, complex);
        }

        public Input input(String name, String type) {
            Input input = new Input(name, type.equals("long") ? Kind.LONG : Kind.INT);
            if (!inputs.add(input)) {
                complex = true;
            }
            return input;
        }

        // Любая конструкция с возможным побочным эффектом исключает всё выражение из доказательства.
        public Term term(Expression raw) {
            if (++nodes > 32) {
                return null;
            }
            Expression e = Nodes.unwrap(raw);
            Term cached = known.get(e);
            if (cached != null) {
                nodes += SymbolicSummary.collect(cached, inputs, 32 - nodes);
                complex = true;
                return nodes <= 32 ? cached : null;
            }
            if (e instanceof NameExpr n) {
                String type = types.get(n.getNameAsString());
                return type != null && INTEGRAL.contains(type) ? input(n.getNameAsString(), type) : null;
            }
            if (e instanceof FieldAccessExpr access
                    && access.getScope() instanceof NameExpr owner
                    && (access.getNameAsString().equals("MIN_VALUE")
                            || access.getNameAsString().equals("MAX_VALUE"))
                    && LocalTypes.findDeclaration(owner).isEmpty()) {
                IntegralRange limit = IntegralRange.limit(owner.getNameAsString(), access.getNameAsString());
                return limit == null ? null : new Literal(limit.min(), limit.wide());
            }
            if (e instanceof FieldAccessExpr f && f.getNameAsString().equals("length")) {
                String key = arrayKey(f.getScope());
                if (key == null) {
                    return null;
                }
                Input input = new Input(key, Kind.LENGTH);
                inputs.add(input);
                return input;
            }
            try {
                if (e instanceof IntegerLiteralExpr i) {
                    return new Literal(i.asNumber().intValue(), false);
                }
                if (e instanceof LongLiteralExpr l) {
                    return new Literal(l.asNumber().longValue(), true);
                }
                if (e instanceof CharLiteralExpr c) {
                    return new Literal(c.asChar(), false);
                }
            } catch (IllegalArgumentException ex) {
                return null;
            }
            if (e instanceof CastExpr c && INTEGRAL.contains(c.getType().asString())) {
                Term value = term(c.getExpression());
                complex = true;
                return value == null ? null : new Cast(c.getType().asString(), value);
            }
            if (e instanceof ConditionalExpr c && Nodes.unwrap(c.getCondition()) instanceof BinaryExpr test) {
                switch (test.getOperator()) {
                    case LESS, LESS_EQUALS, EQUALS, NOT_EQUALS, GREATER, GREATER_EQUALS -> {
                        complex = true;
                        Term l = term(test.getLeft()), r = term(test.getRight());
                        Term yes = term(c.getThenExpr()), no = term(c.getElseExpr());
                        if (l == null || r == null || yes == null || no == null) {
                            return null;
                        }
                        return new Select(new Comparison(l, test.getOperator(), r), yes, no);
                    }
                    default -> {
                        return null;
                    }
                }
            }
            if (e instanceof UnaryExpr u) {
                Term value = term(u.getExpression());
                if (value == null) {
                    return null;
                }
                return switch (u.getOperator()) {
                    case PLUS -> value;
                    case MINUS -> new Operation(ZERO, MINUS, value);
                    case BITWISE_COMPLEMENT -> new Operation(new Literal(-1, false), XOR, value);
                    default -> null;
                };
            }
            if (e instanceof BinaryExpr b) {
                complex = true;
                return switch (b.getOperator()) {
                    case PLUS,
                            MINUS,
                            MULTIPLY,
                            DIVIDE,
                            REMAINDER,
                            BINARY_AND,
                            BINARY_OR,
                            XOR,
                            LEFT_SHIFT,
                            SIGNED_RIGHT_SHIFT,
                            UNSIGNED_RIGHT_SHIFT -> {
                        Term left = term(b.getLeft()), right = term(b.getRight());
                        yield left == null || right == null ? null : new Operation(left, b.getOperator(), right);
                    }
                    default -> null;
                };
            }
            return null;
        }
    }
}
