package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.performance.QueueSizes;
import ru.akvine.zond.rules.performance.RepeatedSearchRule;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.ShiftBounds;
import ru.akvine.zond.rules.support.Types;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class SizeComparedToZeroRule extends RepeatedSearchRule {
    private static final String SIZE = "size";
    private static final String LENGTH = "length";
    private static final Set<String> CONTAINERS = Set.of("Collection", "Map");
    private static final String IS_EMPTY = "isEmpty";
    private static final String ZERO = "0";
    private static final String ONE = "1";

    @Override
    public String code() {
        return RuleCodes.SIZE_COMPARED_TO_ZERO_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет size() == 0 и length() == 0 вместо isEmpty()";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        QueueSizes sizes = new QueueSizes(sources, targetJava());
        return sources.stream().flatMap(source -> checkComparisons(source, sizes).stream()).toList();
    }

    public List<Violation> checkComparisons(SourceFile sourceFile, QueueSizes sizes) {
        return sourceFile.nodesOf(BinaryExpr.class).stream()
                .filter(comparison -> !isInsideIsEmpty(comparison))
                .flatMap(comparison -> findEmptinessCheck(comparison)
                        .filter(ignored -> !costReported(comparison, sizes))
                        .map(replacement -> violation(sourceFile, comparison,
                                "'" + Nodes.text(comparison) + "' проверяет пустоту. Выразите условие через "
                                        + replacement + ". Для некоторых коллекций это позволяет избежать подсчёта элементов."))
                        .stream())
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    /** Для подтверждённого повторного обхода та же рекомендация есть в jr:1300. */
    public static boolean costReported(BinaryExpr comparison, QueueSizes sizes) {
        if (!sizes.present()) {
            return false;
        }
        if (Nodes.unwrap(comparison.getLeft()) instanceof MethodCallExpr call) {
            return sizes.repeated(call) != null;
        }
        return Nodes.unwrap(comparison.getRight()) instanceof MethodCallExpr call && sizes.repeated(call) != null;
    }

    private Optional<String> findEmptinessCheck(BinaryExpr comparison) {
        Expression left = Nodes.unwrap(comparison.getLeft());
        Expression right = Nodes.unwrap(comparison.getRight());
        if (left instanceof MethodCallExpr call) {
            return replacement(call, comparison.getOperator(), right);
        }
        if (right instanceof MethodCallExpr call) {
            return replacement(call, ShiftBounds.reverse(comparison.getOperator()), left);
        }
        return Optional.empty();
    }

    private Optional<String> replacement(MethodCallExpr call, BinaryExpr.Operator operator, Expression bound) {
        if (call.getScope().isEmpty() || !call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        boolean zero = isLiteral(bound, ZERO);
        boolean one = isLiteral(bound, ONE);
        boolean empty = zero && (operator == BinaryExpr.Operator.EQUALS || operator == BinaryExpr.Operator.LESS_EQUALS)
                || one && operator == BinaryExpr.Operator.LESS;
        boolean nonEmpty = zero && (operator == BinaryExpr.Operator.NOT_EQUALS || operator == BinaryExpr.Operator.GREATER)
                || one && operator == BinaryExpr.Operator.GREATER_EQUALS;
        if (!empty && !nonEmpty) {
            return Optional.empty();
        }
        Expression scope = call.getScope().get();
        boolean valid = switch (call.getNameAsString()) {
            case SIZE -> Types.isKindOf(scope, CONTAINERS)
                    .orElseGet(() -> LinearSources.isCollection(scope) || LinearSources.isMap(scope));
            case LENGTH -> LibraryTypes.isType(scope, "java.lang.String");
            default -> false;
        };
        if (!valid) {
            return Optional.empty();
        }
        return Optional.of((nonEmpty ? "!" : "") + Nodes.text(scope) + ".isEmpty()");
    }

    private boolean isLiteral(Expression expression, String value) {
        return expression.isIntegerLiteralExpr() && value.equals(expression.asIntegerLiteralExpr().getValue());
    }

    // Собственный isEmpty() коллекции как раз и пишется через size() == 0
    private boolean isInsideIsEmpty(BinaryExpr comparison) {
        return Nodes.enclosingCallable(comparison)
                .filter(callable -> callable instanceof MethodDeclaration method
                        && IS_EMPTY.equals(method.getNameAsString()))
                .isPresent();
    }
}
