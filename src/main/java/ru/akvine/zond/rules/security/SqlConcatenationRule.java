package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractTaintRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.Taint;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class SqlConcatenationRule extends AbstractTaintRule {
    private static final String PLACEHOLDER = "?";
    private static final String RECOMMENDATION = " Передавайте значения через параметры, а имена таблиц и колонок"
            + " выбирайте из разрешённого списка.";

    // Строка должна именно начинаться как запрос, иначе под правило попадут сообщения логов со словами select / from.
    // {call proc(?)} и {? = call proc(?)} - вызов хранимой процедуры в синтаксисе JDBC
    private static final Pattern SQL = Pattern.compile(
            "^\\s*(select\\b.+\\bfrom\\b|insert\\s+into\\b|update\\s+\\S+\\s+set\\b|delete\\s+from\\b"
                    + "|\\{\\s*(\\?\\s*=\\s*)?call\\b)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    @Override
    public String code() {
        return RuleCodes.SQL_CONCATENATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет внешние данные в тексте SQL и JPQL при конкатенации, форматировании и сборке запроса";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile, Taint taint) {
        List<Violation> violations = new ArrayList<>();
        Set<Expression> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        for (BinaryExpr concatenation : sourceFile.nodesOf(BinaryExpr.class)) {
            if (concatenation.getOperator() != BinaryExpr.Operator.PLUS || isPartOfConcatenation(concatenation)) {
                continue;
            }
            List<Expression> operands = new ArrayList<>();
            flatten(concatenation, operands);

            StringBuilder text = new StringBuilder();
            for (Expression operand : operands) {
                if (operand.isStringLiteralExpr()) {
                    text.append(operand.asStringLiteralExpr().asString());
                } else if (operand.isTextBlockLiteralExpr()) {
                    text.append(operand.asTextBlockLiteralExpr().asString());
                } else {
                    text.append(PLACEHOLDER);
                }
            }
            // Прослеживание дорогое: только для склеек, которые и правда собирают запрос
            if (!SQL.matcher(text).find()) {
                continue;
            }
            List<String> clientData = new ArrayList<>();
            for (Expression operand : operands) {
                // Лишний аргумент String.format или выбор между константами не меняет текст произвольно.
                if (!operand.isLiteralExpr() && !constantFormat(operand)) {
                    taint.findSource(operand).ifPresent(found -> clientData.add(operand + " (" + found.describe() + ")"));
                }
            }
            if (!clientData.isEmpty()) {
                reported.add(concatenation);
                violations.add(violation(sourceFile, concatenation,
                        "В SQL-запрос конкатенацией попадает " + String.join(", ", clientData) + "." + RECOMMENDATION));
            }
        }
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!DynamicQueryInputs.accepts(call)) {
                continue;
            }
            Expression query = Nodes.unwrap(call.getArgument(0));
            if (alreadyReported(query, reported)) {
                continue;
            }
            Set<String> inputs = new LinkedHashSet<>();
            Node owner = Nodes.enclosingCallable(query).orElse(null);
            boolean localSource = false;
            for (Expression part : new DynamicQueryInputs().usedIn(query)) {
                if (!alreadyReported(part, reported)) {
                    Optional<Taint.Source> origin = taint.findSource(part).filter(Taint.Source::isDirectInput);
                    if (origin.isPresent()) {
                        inputs.add(origin.get().describe());
                        localSource |= owner != null && owner == origin.get().callable();
                    }
                }
            }
            if (!inputs.isEmpty()) {
                Violation finding = violation(sourceFile, query,
                        "В текст запроса могут попасть внешние данные (" + String.join(", ", inputs) + ")." + RECOMMENDATION);
                // На пути из другого метода могли проверять отдельные поля переданного объекта.
                violations.add(!localSource && finding.confidence() == Confidence.CONFIRMED
                        ? finding.withConfidence(Confidence.PROBABLE) : finding);
            } else {
                taint.takeConfidence();
            }
        }
        return violations;
    }

    public boolean constantFormat(Expression operand) {
        return operand instanceof MethodCallExpr call
                && ("format".equals(call.getNameAsString()) || "formatted".equals(call.getNameAsString()))
                && !QueryVariants.resolve(operand).isEmpty();
    }

    public boolean alreadyReported(Expression expression, Set<Expression> reported) {
        return !reported.isEmpty() && (reported.contains(expression)
                || expression.findAncestor(BinaryExpr.class).filter(reported::contains).isPresent()
                || expression.isNameExpr() && LocalTypes.findInitializer(expression)
                        .map(Nodes::unwrap).filter(reported::contains).isPresent());
    }

    // Данные попадают в запрос к базе: экранирование для другого места их не обезвреживает
    @Override
    protected Taint.Sink sink() {
        return Taint.Sink.SQL;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }

    // "a" + b + "c" разбирается как ("a" + b) + "c": проверяем только самое внешнее выражение
    private boolean isPartOfConcatenation(BinaryExpr expression) {
        Node parent = expression.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr) {
            parent = parent.getParentNode().orElse(null);
        }
        return parent instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS;
    }

    private void flatten(Expression expression, List<Expression> operands) {
        Expression value = Nodes.unwrap(expression);
        if (value.isBinaryExpr() && value.asBinaryExpr().getOperator() == BinaryExpr.Operator.PLUS) {
            flatten(value.asBinaryExpr().getLeft(), operands);
            flatten(value.asBinaryExpr().getRight(), operands);
        } else {
            operands.add(value);
        }
    }
}
