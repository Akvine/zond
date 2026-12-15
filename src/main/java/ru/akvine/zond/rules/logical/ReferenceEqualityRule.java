package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.AssertStmt;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class ReferenceEqualityRule extends AbstractRule {
    private static final String STRING = "String";
    private static final Set<String> BOXED_TYPES = Set.of("Integer", "Long", "Short", "Byte", "Character", "Double", "Float");
    private static final String INTERN = "intern";
    private static final Set<String> VALUE_TYPES = Set.of(
            "Optional", "OptionalInt", "OptionalLong", "OptionalDouble", "LocalDate", "LocalTime",
            "LocalDateTime", "OffsetDateTime", "OffsetTime", "ZonedDateTime", "Instant", "Duration",
            "Period", "Year", "YearMonth", "MonthDay", "UUID", "BigInteger", "BigDecimal");
    private static final Set<String> STORING = Set.of("put", "putIfAbsent", "add", "set", "offer", "push");
    private static final Pattern CONSTANT_NAME = Pattern.compile("[A-Z][A-Z0-9_]*");
    // equals, equalsIgnoreCase, contentEquals, compareTo, compare, regionMatches
    private static final Pattern CONTENT_COMPARISON = Pattern.compile("(?i).*(equals|compare|matches).*");
    private static final Set<BinaryExpr.Operator> ARITHMETIC = Set.of(
            BinaryExpr.Operator.PLUS, BinaryExpr.Operator.MINUS, BinaryExpr.Operator.MULTIPLY, BinaryExpr.Operator.DIVIDE,
            BinaryExpr.Operator.REMAINDER, BinaryExpr.Operator.BINARY_AND, BinaryExpr.Operator.BINARY_OR,
            BinaryExpr.Operator.XOR, BinaryExpr.Operator.LEFT_SHIFT, BinaryExpr.Operator.SIGNED_RIGHT_SHIFT,
            BinaryExpr.Operator.UNSIGNED_RIGHT_SHIFT);

    @Override
    public String code() {
        return RuleCodes.REFERENCE_EQUALITY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет сравнение строк, числовых оберток, Optional, UUID и дат по ссылке вместо equals";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (BinaryExpr comparison : sourceFile.nodesOf(BinaryExpr.class)) {
            if (comparison.getOperator() != BinaryExpr.Operator.EQUALS
                    && comparison.getOperator() != BinaryExpr.Operator.NOT_EQUALS) {
                continue;
            }

            Expression left = Nodes.unwrap(comparison.getLeft());
            Expression right = Nodes.unwrap(comparison.getRight());
            // Сравнение ссылок задумано: assert v == TIMESTAMP_FIELD_NAME, name == name.intern(), key != normalized
            if (left.isNullLiteralExpr() || right.isNullLiteralExpr() || isIntendedIdentity(comparison, left, right)) {
                continue;
            }

            Optional<String> leftType = comparisonType(left);
            Optional<String> rightType = comparisonType(right);
            String operator = comparison.getOperator().asString();

            if (leftType.equals(rightType) && leftType.filter("Boolean"::equals).isPresent()
                    && LibraryTypes.matches(left, Set.of("Boolean")) && LibraryTypes.matches(right, Set.of("Boolean"))
                    && !isBooleanConstant(left) && !isBooleanConstant(right)) {
                violations.add(violation(sourceFile, comparison, "Обе стороны '" + comparison
                        + "' имеют тип Boolean. Разные экземпляры могут хранить одно значение."
                        + " Для сравнения значений используйте Objects.equals").withLevel(ErrorLevel.MINOR));
            } else if (isIdentityOrdering(comparison, left, right) || isIdentityOrdering(comparison, right, left)) {
                violations.add(violation(sourceFile, comparison, "Проверка '" + comparison
                        + "' различает ссылки при вычислении порядка. Проверьте согласованность с equals")
                        .withLevel(ErrorLevel.MINOR));
            } else if (leftType.filter(STRING::equals).isPresent() || rightType.filter(STRING::equals).isPresent()) {
                violations.add(violation(sourceFile, comparison,
                        "Сравнение строк через " + operator + " в '" + comparison + "': сравниваются ссылки,"
                                + " а не содержимое; используйте equals"));
            } else if (leftType.equals(rightType) && leftType.filter(VALUE_TYPES::contains).isPresent()
                    && isLibraryValue(left) && isLibraryValue(right)) {
                violations.add(violation(sourceFile, comparison,
                        "Оператор " + operator + " в '" + comparison + "' сравнивает ссылки на " + leftType.get()
                                + ". Для сравнения значений используйте "
                                + (comparison.getOperator() == BinaryExpr.Operator.NOT_EQUALS ? "!" : "")
                                + "Objects.equals(" + left + ", " + right + ")"));
            } else if (leftType.filter(BOXED_TYPES::contains).isPresent()
                    && rightType.filter(BOXED_TYPES::contains).isPresent()
                    && !isPrimitiveValue(left) && !isPrimitiveValue(right)) {
                // Обертка против примитива распаковывается и сравнивается по значению, поэтому нужны обе обертки
                violations.add(violation(sourceFile, comparison,
                        "Сравнение оберток " + leftType.get() + " через " + operator + " в '" + comparison
                                + "': сравниваются ссылки, вне кэша значений результат будет false;"
                                + " используйте equals"));
            }
        }
        return violations;
    }

    public Optional<String> comparisonType(Expression expression) {
        Optional<String> name = LocalTypes.typeOf(expression);
        if (name.isEmpty() || name.get().isEmpty() || !Character.isUpperCase(name.get().charAt(0))) {
            return name;
        }
        return LibraryTypes.parameter(expression, name.get())
                .flatMap(parameter -> parameter.getTypeBound().stream()
                        .map(bound -> bound.getNameAsString()).filter(STRING::equals).findFirst())
                .or(() -> name);
    }

    public boolean isBooleanConstant(Expression expression) {
        if (expression.isFieldAccessExpr()) {
            return Set.of("TRUE", "FALSE").contains(expression.asFieldAccessExpr().getNameAsString())
                    && MethodCalls.isType(expression.asFieldAccessExpr().getScope(), "Boolean");
        }
        return LocalTypes.findInitializer(expression).map(Nodes::unwrap)
                .filter(value -> value.isBooleanLiteralExpr() || value instanceof MethodCallExpr call
                        && MethodCalls.isCallOn(call, "Boolean", "valueOf")).isPresent();
    }

    public boolean isIdentityOrdering(BinaryExpr comparison, Expression self, Expression other) {
        if (!self.isThisExpr() || comparison.getOperator() != BinaryExpr.Operator.EQUALS
                || !(comparison.getParentNode().orElse(null) instanceof ConditionalExpr choice)
                || choice.getCondition() != comparison || !choice.getThenExpr().toString().equals("0")
                || !Set.of("1", "-1").contains(choice.getElseExpr().toString())) {
            return false;
        }
        MethodDeclaration method = comparison.findAncestor(MethodDeclaration.class).orElse(null);
        if (method == null || method.getNameAsString().equals("compareTo")) {
            return false;
        }
        return method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                && LocalTypes.typeOf(other).filter(owner.getNameAsString()::equals).isPresent()
                && owner.getMethodsByName("equals").stream().anyMatch(MethodCalls::overridesObjectEquals);
    }

    public boolean isLibraryValue(Expression expression) {
        String name = LocalTypes.typeOf(expression).orElseThrow();
        Optional<String> resolved = Types.resolve(expression).filter(type -> type.isReferenceType())
                .map(type -> type.asReferenceType().getQualifiedName());
        if (resolved.isPresent()) {
            return isValueClass(resolved.get(), name);
        }
        return expression.findCompilationUnit().filter(unit -> unit.getTypes().stream()
                        .noneMatch(type -> type.getNameAsString().equals(name)))
                .filter(unit -> unit.getImports().stream().noneMatch(item -> item.getNameAsString().endsWith("." + name)
                        && !isValueClass(item.getNameAsString(), name))).isPresent();
    }

    public boolean isValueClass(String qualifiedName, String name) {
        return qualifiedName.equals("java.util." + name) || qualifiedName.equals("java.time." + name)
                || qualifiedName.equals("java.math." + name) || qualifiedName.equals("com.google.common.base.Optional");
    }

    private boolean isIntendedIdentity(BinaryExpr comparison, Expression left, Expression right) {
        return comparison.findAncestor(AssertStmt.class).isPresent()
                || comparison.findAll(MethodCallExpr.class).stream().anyMatch(call -> INTERN.equals(call.getNameAsString()))
                || isSameInstanceCheck(left, right) || isSameInstanceCheck(right, left)
                || isFastPathBeforeEquals(comparison, left, right) || isSameObjectShortcut(comparison)
                || isSentinel(comparison, left) || isSentinel(comparison, right);
    }

    // return this.id == id ? this : new Category(id, name): та же ссылка - можно вернуть себя, иначе создается
    // копия. Ошибиться здесь нельзя: на разные объекты с равным значением ответом будет просто лишняя копия
    private boolean isSameObjectShortcut(BinaryExpr comparison) {
        if (comparison.getOperator() != BinaryExpr.Operator.EQUALS) {
            return false;
        }
        Node parent = comparison.getParentNode().orElse(null);
        if (parent instanceof EnclosedExpr) {
            parent = parent.getParentNode().orElse(null);
        }
        if (parent instanceof ConditionalExpr choice) {
            return Nodes.unwrap(choice.getThenExpr()).isThisExpr();
        }
        return parent instanceof IfStmt branch && returned(branch.getThenStmt())
                .filter(value -> Nodes.unwrap(value).isThisExpr())
                .isPresent();
    }

    private Optional<Expression> returned(Statement statement) {
        Statement single = statement instanceof BlockStmt block && block.getStatements().size() == 1
                ? block.getStatement(0)
                : statement;
        return single instanceof ReturnStmt returnStatement ? returnStatement.getExpression() : Optional.empty();
    }

    // a == b || a.equals(b), if (s1 == s2) return true; ... s1.equals(s2): одна и та же ссылка - быстрый ответ,
    // а содержимое сравнивает equals рядом
    private boolean isFastPathBeforeEquals(BinaryExpr comparison, Expression left, Expression right) {
        Optional<Node> scope = comparison.getParentNode()
                .filter(parent -> parent instanceof BinaryExpr either && either.getOperator() == BinaryExpr.Operator.OR)
                .or(() -> comparison.getParentNode()
                        .filter(parent -> parent instanceof IfStmt branch && branch.getCondition() == comparison
                                && comparison.getOperator() == BinaryExpr.Operator.EQUALS
                                && returned(branch.getThenStmt()).isPresent())
                        .flatMap(branch -> Nodes.enclosingCallable(comparison)));
        // Не Set.of: в 'supplier.get() == supplier.get()' тексты операндов совпадают, а он на повторе бросает исключение
        Set<String> operands = new HashSet<>(List.of(left.toString(), right.toString()));
        // if (s1 == s2) return 0; ... return s1.compareTo(s2): содержимое сравнивает не только equals
        return scope.stream()
                .flatMap(node -> node.findAll(MethodCallExpr.class).stream())
                .filter(call -> CONTENT_COMPARISON.matcher(call.getNameAsString()).matches())
                .anyMatch(call -> call.getScope().map(Nodes::unwrap).map(Expression::toString)
                        .filter(operands::contains).isPresent()
                        && call.getArguments().stream().map(Nodes::unwrap).map(Expression::toString)
                        .anyMatch(operands::contains)
                        || operands.size() > 1 && call.getArguments().stream().map(Nodes::unwrap)
                        .map(Expression::toString).collect(Collectors.toSet()).containsAll(operands));
    }

    // namespace == UNKNOWN_NAMESPACE, где сам класс кладет UNKNOWN_NAMESPACE как значение (namespaces.put(prefix,
    // UNKNOWN_NAMESPACE)): константа-метка, и сравнивают именно ее экземпляр
    private boolean isSentinel(BinaryExpr comparison, Expression side) {
        if (!side.isNameExpr() || !CONSTANT_NAME.matcher(side.asNameExpr().getNameAsString()).matches()) {
            return false;
        }
        String name = side.asNameExpr().getNameAsString();
        return comparison.findAncestor(TypeDeclaration.class).stream()
                .flatMap(type -> ((Node) type).findAll(NameExpr.class).stream())
                .filter(usage -> usage != side && usage.getNameAsString().equals(name))
                .anyMatch(usage -> usage.getParentNode()
                        .filter(parent -> parent instanceof MethodCallExpr call && STORING.contains(call.getNameAsString())
                                && call.getArguments().stream().anyMatch(argument -> argument == usage)
                                || parent instanceof AssignExpr assignment && assignment.getValue() == usage
                                || parent instanceof ReturnStmt)
                        .isPresent());
    }

    /**
     * String normalizedKey = normalizeKeyPrefix(entry.getKey(), prefix); if (normalizedKey != entry.getKey()):
     * метод возвращает тот же объект, если менять нечего, и сравнение ссылок отвечает "изменилось ли"
     */
    private boolean isSameInstanceCheck(Expression result, Expression original) {
        return result.isNameExpr() && LocalTypes.findInitializer(result)
                .map(Nodes::unwrap)
                .filter(Expression::isMethodCallExpr)
                .filter(initializer -> initializer.asMethodCallExpr().getArguments().stream()
                        .anyMatch(argument -> argument.toString().equals(original.toString())))
                .isPresent();
    }

    // total == failed + successful: арифметика распаковывает обертки, и сравниваются числа
    private boolean isPrimitiveValue(Expression expression) {
        return expression.isLiteralExpr() || expression.isUnaryExpr()
                || expression.isBinaryExpr() && ARITHMETIC.contains(expression.asBinaryExpr().getOperator());
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
