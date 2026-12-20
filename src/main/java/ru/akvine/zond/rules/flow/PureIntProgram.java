package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.PrimitiveType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntBinaryOperator;
import java.util.function.ToIntFunction;

/**
 * Программа для небольшого подмножества Java без побочных эффектов и исключений.
 * Значения int передаются напрямую, boolean кодируется значениями 0 и 1.
 * Ключ включает выбранные тела вызовов, но не расположение строк и комментарии.
 */
public record PureIntProgram(
        String key, int arity, int cost, List<ToIntFunction<int[]>> instructions) {
    private static final int MAX_EXPANDED_COST = 256;
    private static final int MAX_DEPTH = 20;
    private static final int MAX_LOCALS = 16;

    public int evaluate(int[] arguments) {
        int[] frame = Arrays.copyOf(arguments, arity + instructions.size());
        int slot = arity;
        for (ToIntFunction<int[]> instruction : instructions) {
            frame[slot++] = instruction.applyAsInt(frame);
        }
        return frame[slot - 1];
    }

    public static boolean fixedTarget(MethodDeclaration method) {
        return method.isStatic() || method.isPrivate() || method.isFinal()
                || method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner && owner.isFinal()
                || method.getParentNode().orElse(null) instanceof RecordDeclaration;
    }

    public static boolean accepts(MethodDeclaration method) {
        return fixedTarget(method) && !method.isSynchronized() && method.getAnnotations().isEmpty()
                && supportedType(method.getType()) && method.getParameters().size() <= MAX_LOCALS
                && method.getBody().filter(body -> !body.getStatements().isEmpty()
                        && body.getStatements().size() <= MAX_LOCALS + 1).isPresent()
                && method.getParameters().stream().allMatch(PureIntProgram::supportedParameter);
    }

    private static boolean supportedParameter(Parameter parameter) {
        return !parameter.isVarArgs() && parameter.getAnnotations().isEmpty() && supportedType(parameter.getType());
    }

    private static boolean supportedType(Type type) {
        return type instanceof PrimitiveType primitive && type.getAnnotations().isEmpty()
                && (primitive.getType() == PrimitiveType.Primitive.INT
                        || primitive.getType() == PrimitiveType.Primitive.BOOLEAN);
    }

    public static final class Compiler {
        private final Function<MethodCallExpr, PureIntProgram> lookup;
        private final Map<String, Integer> slots = new HashMap<>();
        private final StringBuilder signature = new StringBuilder("pure-int-v3\n");
        private final Set<String> constants = new HashSet<>();
        private TypeDeclaration<?> declaringType;
        private int cost;

        public Compiler(Function<MethodCallExpr, PureIntProgram> lookup) {
            this.lookup = lookup;
        }

        public PureIntProgram compile(MethodDeclaration method) {
            if (!(method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
                return null;
            }
            declaringType = owner;
            signature.append(owner.getFullyQualifiedName().orElse(owner.getNameAsString()))
                    .append('#').append(method.getSignature()).append(':').append(method.getType()).append('\n');
            for (Parameter parameter : method.getParameters()) {
                slots.put(parameter.getNameAsString(), slots.size());
            }
            List<Statement> statements = method.getBody().orElseThrow().getStatements();
            List<ToIntFunction<int[]>> instructions = new ArrayList<>(statements.size());
            int index = 0;
            while (index < statements.size() - 1 && statements.get(index).isExpressionStmt()) {
                ToIntFunction<int[]> operation = initialize(statements.get(index++));
                if (operation == null) {
                    return null;
                }
                instructions.add(operation);
            }
            ToIntFunction<int[]> result = returned(statements.subList(index, statements.size()), 0);
            if (result == null || cost > MAX_EXPANDED_COST) {
                return null;
            }
            instructions.add(result);
            return new PureIntProgram(MethodStore.hash(signature.toString()),
                    method.getParameters().size(), cost, List.copyOf(instructions));
        }

        // Разрешены ранние return и if/else, когда каждый путь заканчивается возвратом значения.
        private ToIntFunction<int[]> returned(List<Statement> statements, int depth) {
            if (depth > MAX_DEPTH || statements.isEmpty() || ++cost > MAX_EXPANDED_COST) {
                return null;
            }
            Statement first = statements.getFirst();
            if (first instanceof IfStmt branch) {
                List<Statement> otherwise = statements.subList(1, statements.size());
                if (branch.getElseStmt().isPresent()) {
                    if (!otherwise.isEmpty()) {
                        return null;
                    }
                    otherwise = List.of(branch.getElseStmt().get());
                }
                signature.append("if ");
                ToIntFunction<int[]> test = read(branch.getCondition(), depth + 1);
                ToIntFunction<int[]> yes = returned(List.of(branch.getThenStmt()), depth + 1);
                ToIntFunction<int[]> no = returned(otherwise, depth + 1);
                return choose(test, yes, no);
            }
            if (statements.size() != 1) {
                return null;
            }
            if (first.isBlockStmt()) {
                return returned(first.asBlockStmt().getStatements(), depth + 1);
            }
            if (!first.isReturnStmt()) {
                return null;
            }
            signature.append("return ");
            return first.asReturnStmt().getExpression().map(value -> read(value, depth + 1)).orElse(null);
        }

        private ToIntFunction<int[]> choose(ToIntFunction<int[]> test, ToIntFunction<int[]> yes,
                                           ToIntFunction<int[]> no) {
            if (test == null || yes == null || no == null) {
                return null;
            }
            return frame -> test.applyAsInt(frame) != 0 ? yes.applyAsInt(frame) : no.applyAsInt(frame);
        }

        private ToIntFunction<int[]> initialize(Statement statement) {
            if (!statement.isExpressionStmt()
                    || !(statement.asExpressionStmt().getExpression() instanceof VariableDeclarationExpr declaration)
                    || !declaration.isFinal() || declaration.getVariables().size() != 1) {
                return null;
            }
            VariableDeclarator variable = declaration.getVariable(0);
            if (!supportedType(variable.getType())) {
                return null;
            }
            signature.append("local ");
            ToIntFunction<int[]> value = variable.getInitializer().map(expr -> read(expr, 0)).orElse(null);
            if (value == null || slots.putIfAbsent(variable.getNameAsString(), slots.size()) != null) {
                return null;
            }
            return value;
        }

        private ToIntFunction<int[]> read(Expression raw, int depth) {
            if (depth > MAX_DEPTH || ++cost > MAX_EXPANDED_COST) {
                return null;
            }
            Expression expr = Nodes.unwrap(raw);
            if (expr instanceof ConditionalExpr choice) {
                signature.append("choice ");
                return choose(read(choice.getCondition(), depth + 1), read(choice.getThenExpr(), depth + 1),
                        read(choice.getElseExpr(), depth + 1));
            }
            if (expr instanceof BooleanLiteralExpr literal) {
                int value = literal.getValue() ? 1 : 0;
                signature.append("bool").append(value).append(' ');
                return frame -> value;
            }
            if (expr instanceof IntegerLiteralExpr literal) {
                int value = literal.asNumber().intValue();
                signature.append("i").append(value).append(' ');
                return frame -> value;
            }
            if (expr instanceof NameExpr name) {
                Integer slot = constants.isEmpty() ? slots.get(name.getNameAsString()) : null;
                if (slot == null) {
                    return constant(name.getNameAsString(), depth);
                }
                signature.append("p").append(slot).append(' ');
                return frame -> frame[slot];
            }
            if (expr instanceof FieldAccessExpr field && field.getScope() instanceof NameExpr qualifier
                    && qualifier.getNameAsString().equals(declaringType.getNameAsString())
                    && !slots.containsKey(qualifier.getNameAsString())) {
                return constant(field.getNameAsString(), depth);
            }
            if (expr instanceof MethodCallExpr call && constants.isEmpty()) {
                return invoke(call, depth);
            }
            if (expr instanceof UnaryExpr unary) {
                signature.append("u").append(unary.getOperator()).append(' ');
                ToIntFunction<int[]> value = read(unary.getExpression(), depth + 1);
                if (value == null) {
                    return null;
                }
                return switch (unary.getOperator()) {
                    case PLUS -> value;
                    case MINUS -> frame -> -value.applyAsInt(frame);
                    case LOGICAL_COMPLEMENT -> frame -> value.applyAsInt(frame) == 0 ? 1 : 0;
                    case BITWISE_COMPLEMENT -> frame -> ~value.applyAsInt(frame);
                    default -> null;
                };
            }
            if (expr instanceof BinaryExpr binary) {
                signature.append("b").append(binary.getOperator()).append(' ');
                ToIntFunction<int[]> left = read(binary.getLeft(), depth + 1);
                ToIntFunction<int[]> right = read(binary.getRight(), depth + 1);
                if (left == null || right == null) {
                    return null;
                }
                if (binary.getOperator() == BinaryExpr.Operator.AND) {
                    return frame -> left.applyAsInt(frame) != 0 ? right.applyAsInt(frame) : 0;
                }
                if (binary.getOperator() == BinaryExpr.Operator.OR) {
                    return frame -> left.applyAsInt(frame) != 0 ? 1 : right.applyAsInt(frame);
                }
                IntBinaryOperator operator = operation(binary.getOperator());
                return operator == null ? null : frame -> operator.applyAsInt(left.applyAsInt(frame), right.applyAsInt(frame));
            }
            return null;
        }

        private ToIntFunction<int[]> constant(String name, int depth) {
            VariableDeclarator variable = DeclaredMembers.of(declaringType).field(name).orElse(null);
            if (variable == null || !supportedType(variable.getType()) || variable.getInitializer().isEmpty()
                    || !(variable.getParentNode().orElse(null) instanceof FieldDeclaration field)
                    || !field.isStatic() || !field.isFinal() || !field.getAnnotations().isEmpty()
                    || !constants.add(name)) {
                return null;
            }
            try {
                // Инициализатор поля не видит параметры и локальные переменные метода.
                signature.append("const ").append(name).append(':').append(variable.getType()).append(' ');
                return read(variable.getInitializer().get(), depth + 1);
            } finally {
                constants.remove(name);
            }
        }

        private ToIntFunction<int[]> invoke(MethodCallExpr call, int depth) {
            if (call.getArguments().size() > MAX_LOCALS
                    || call.getScope().filter(scope -> !scope.isNameExpr() && !scope.isThisExpr()).isPresent()) {
                return null;
            }
            PureIntProgram target = lookup.apply(call);
            if (target == null || target.arity() != call.getArguments().size()) {
                return null;
            }
            // Учитываем повторные вызовы одной и той же функции. У ромба зависимостей
            // число разных тел может быть небольшим даже при экспоненциальном числе вызовов.
            cost += target.cost();
            if (cost > MAX_EXPANDED_COST) {
                return null;
            }
            signature.append("call ").append(target.key()).append(' ');
            List<ToIntFunction<int[]>> arguments = new ArrayList<>(target.arity());
            for (Expression argument : call.getArguments()) {
                ToIntFunction<int[]> value = read(argument, depth + 1);
                if (value == null) {
                    return null;
                }
                arguments.add(value);
            }
            return frame -> {
                int[] values = new int[arguments.size()];
                for (int i = 0; i < values.length; i++) {
                    values[i] = arguments.get(i).applyAsInt(frame);
                }
                return target.evaluate(values);
            };
        }

        private static IntBinaryOperator operation(BinaryExpr.Operator operator) {
            return switch (operator) {
                case EQUALS -> (left, right) -> left == right ? 1 : 0;
                case NOT_EQUALS -> (left, right) -> left != right ? 1 : 0;
                case GREATER -> (left, right) -> left > right ? 1 : 0;
                case GREATER_EQUALS -> (left, right) -> left >= right ? 1 : 0;
                case LESS -> (left, right) -> left < right ? 1 : 0;
                case LESS_EQUALS -> (left, right) -> left <= right ? 1 : 0;
                case PLUS -> Integer::sum;
                case MINUS -> (left, right) -> left - right;
                case MULTIPLY -> (left, right) -> left * right;
                case BINARY_AND -> (left, right) -> left & right;
                case BINARY_OR -> (left, right) -> left | right;
                case XOR -> (left, right) -> left ^ right;
                case LEFT_SHIFT -> (left, right) -> left << right;
                case SIGNED_RIGHT_SHIFT -> (left, right) -> left >> right;
                case UNSIGNED_RIGHT_SHIFT -> (left, right) -> left >>> right;
                default -> null;
            };
        }
    }
}
