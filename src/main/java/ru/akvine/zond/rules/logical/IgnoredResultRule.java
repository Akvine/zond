package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.TryStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryResultUsage;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.TestDoubles;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class IgnoredResultRule extends AbstractRule {
    // Методы этих классов объект не меняют, а возвращают новый
    private static final Set<String> IMMUTABLE_TYPES = Set.of(
            "String", "BigDecimal", "BigInteger", "LocalDate", "LocalDateTime", "LocalTime", "ZonedDateTime",
            "OffsetDateTime", "Instant", "Duration", "Period");

    // Вызываются ради побочного эффекта или ради проверки с исключением
    private static final Set<String> SIDE_EFFECT_METHODS = Set.of("getChars", "wait", "notify", "notifyAll");
    private static final Set<String> OPTIONAL_TYPES = Set.of("Optional", "OptionalInt", "OptionalLong", "OptionalDouble");
    private static final Set<String> OBJECT_QUERIES = Set.of(
            "equals", "deepEquals", "hash", "hashCode", "isNull", "nonNull", "toString");
    private static final Set<String> COLLECTION_FACTORIES = Set.of("of", "ofEntries", "copyOf", "entry");

    private static final String EXACT_SUFFIX = "Exact";
    // Операции, которые результат лямбды не используют: им нужен только побочный эффект
    private static final Set<String> CONSUMER_METHODS = Set.of(
            "forEach", "forEachOrdered", "forEachRemaining", "ifPresent", "peek");

    @Override
    public String code() {
        return RuleCodes.IGNORED_RESULT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет неиспользованные результаты библиотечных запросов и операций над неизменяемыми объектами";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ExpressionStmt statement : sourceFile.nodesOf(ExpressionStmt.class)) {
            // item -> text.equals(item): тело лямбды-выражения тоже хранится как оператор, но его результат нужен.
            // Кроме лямбды, результат которой отбрасывают: items.forEach(item -> total.add(item.getPrice()))
            boolean isLambdaBody = statement.getParentNode()
                    .filter(parent -> parent instanceof LambdaExpr lambda && !isResultDiscarded(lambda))
                    .isPresent();
            // case A -> text.trim(); в switch-выражении - это значение ветки, а не отдельный оператор
            boolean isSwitchValue = statement.getParentNode()
                    .filter(parent -> parent instanceof SwitchEntry)
                    .flatMap(Node::getParentNode)
                    .filter(parent -> parent instanceof SwitchExpr)
                    .isPresent();
            if (isLambdaBody || isSwitchValue || !statement.getExpression().isMethodCallExpr()) {
                continue;
            }

            MethodCallExpr call = statement.getExpression().asMethodCallExpr();
            String method = call.getNameAsString();
            if (TestDoubles.intercepted(call) || SIDE_EFFECT_METHODS.contains(method) || method.endsWith(EXACT_SUFFIX)
                    || call.getScope().isEmpty() && !method.equals("copyOf") && !method.equals("copyOfRange")) {
                continue;
            }

            if (call.findAncestor(TryStmt.class)
                    .filter(block -> !block.getCatchClauses().isEmpty() && block.getTryBlock().isAncestorOf(call))
                    .isPresent()) {
                continue;
            }
            if (isArrayCopy(call)) {
                violations.add(violation(sourceFile, call, "Результат '" + call
                        + "' отброшен. Копирование возвращает новый массив и не меняет исходный. "
                        + "Проверьте, нужно ли вернуть или сохранить копию"));
                continue;
            }
            if (call.getScope().isEmpty()) {
                continue;
            }
            if (LibraryResultUsage.nonVoidFunction(call)) {
                violations.add(violation(sourceFile, call, "Результат '" + call
                        + "' отброшен. Если нужен только побочный эффект, рассмотрите Consumer вместо Function")
                        .withLevel(ErrorLevel.MINOR));
                continue;
            }
            if (isUnusedQuery(call)) {
                violations.add(violation(sourceFile, call, "Результат '" + call
                        + "' отброшен. Проверьте, не пропущено ли присваивание или условие"));
                continue;
            }
            Optional<String> type = LocalTypes.typeOf(call.getScope().get()).filter(IMMUTABLE_TYPES::contains);
            type.ifPresent(typeName -> violations.add(violation(sourceFile, call,
                    "Результат '" + call + "' не используется: " + typeName + " неизменяем, метод " + method
                            + " возвращает новый объект, а исходный остается прежним")));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    public boolean isArrayCopy(MethodCallExpr call) {
        String name = call.getNameAsString();
        int arguments = call.getArguments().size();
        if (!(name.equals("copyOf") && (arguments == 2 || arguments == 3)
                || name.equals("copyOfRange") && (arguments == 3 || arguments == 4))) {
            return false;
        }
        if (call.getScope().isPresent()) {
            return MethodCalls.isStaticCallOn(call, "java.util.Arrays");
        }
        return !Types.isDeclaredInProject(call) && call.findCompilationUnit()
                .filter(unit -> unit.getImports().stream().anyMatch(item -> item.isStatic()
                        && item.getNameAsString().equals("java.util.Arrays." + name)))
                .filter(unit -> unit.findFirst(MethodDeclaration.class, method ->
                        method.getNameAsString().equals(name)).isEmpty()).isPresent();
    }

    public boolean isUnusedQuery(MethodCallExpr call) {
        String method = call.getNameAsString();
        Expression scope = call.getScope().orElseThrow();
        if (OBJECT_QUERIES.contains(method) && MethodCalls.isStaticCallOn(call, "java.util.Objects")) {
            return true;
        }
        if (COLLECTION_FACTORIES.contains(method) && (MethodCalls.isStaticCallOn(call, "java.util.Map")
                || MethodCalls.isStaticCallOn(call, "java.util.List") || MethodCalls.isStaticCallOn(call, "java.util.Set"))) {
            return true;
        }
        if (method.equals("empty") || method.equals("of") || method.equals("ofNullable")) {
            return OPTIONAL_TYPES.stream().anyMatch(type -> MethodCalls.isStaticCallOn(call, "java.util." + type));
        }
        return LibraryResultUsage.discardedQuery(call);
    }

    // Лямбда передана в forEach, ifPresent, peek: что она вернет, никто не прочитает
    private boolean isResultDiscarded(LambdaExpr lambda) {
        return lambda.getParentNode()
                .filter(parent -> parent instanceof MethodCallExpr)
                .map(parent -> (MethodCallExpr) parent)
                .filter(call -> CONSUMER_METHODS.contains(call.getNameAsString())
                        && call.getArguments().stream().anyMatch(argument -> argument == lambda))
                .isPresent();
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
