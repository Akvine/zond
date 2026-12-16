package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.IfStmt;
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
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

@Component
public class RedundantBooleanReturnRule extends AbstractRule {

    @Override
    public String code() {
        return RuleCodes.REDUNDANT_BOOLEAN_RETURN_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет ветвление, которое возвращает true и false вместо самого условия";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();

        // if (x) { return true; } else { return false; }
        for (IfStmt ifStmt : sourceFile.nodesOf(IfStmt.class)) {
            Optional<Boolean> thenValue = returnedLiteral(ifStmt.getThenStmt());
            Optional<Boolean> elseValue = ifStmt.getElseStmt().flatMap(this::returnedLiteral);
            if (thenValue.isPresent() && elseValue.isPresent() && !thenValue.get().equals(elseValue.get())) {
                violations.add(report(sourceFile, ifStmt, ifStmt.getCondition(), thenValue.get()));
            }
        }

        // x ? true : false
        for (ConditionalExpr ternary : sourceFile.nodesOf(ConditionalExpr.class)) {
            Optional<Boolean> thenValue = literal(ternary.getThenExpr());
            Optional<Boolean> elseValue = literal(ternary.getElseExpr());
            if (thenValue.isPresent() && elseValue.isPresent() && !thenValue.get().equals(elseValue.get())) {
                violations.add(report(sourceFile, ternary, ternary.getCondition(), thenValue.get()));
            } else {
                commonConversion(ternary).ifPresent(replacement -> violations.add(violation(sourceFile, ternary,
                        "Обе ветви преобразуют логическое значение одним способом. Достаточно вызова '"
                                + replacement + "'.")));
            }
        }

        violations.sort(Comparator.comparingInt(Violation::line));
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    public Optional<String> commonConversion(ConditionalExpr conditional) {
        if (!(Nodes.unwrap(conditional.getThenExpr()) instanceof MethodCallExpr yes)
                || !(Nodes.unwrap(conditional.getElseExpr()) instanceof MethodCallExpr no)
                || yes.getArguments().size() != 1 || no.getArguments().size() != 1
                || !yes.getNameAsString().equals(no.getNameAsString())
                || yes.getScope().isEmpty() || !yes.getScope().equals(no.getScope())) {
            return Optional.empty();
        }
        Optional<Boolean> first = literal(yes.getArgument(0));
        Optional<Boolean> second = literal(no.getArgument(0));
        if (first.isEmpty() || second.isEmpty() || first.equals(second) || !booleanConversion(yes)) {
            return Optional.empty();
        }
        String argument = first.get() ? Nodes.text(conditional.getCondition())
                : "!(" + Nodes.text(conditional.getCondition()) + ")";
        // String.valueOf(Boolean) выбирает valueOf(Object), для null исчезло бы распаковывание.
        if (first.get() && !LocalTypes.typeOf(conditional.getCondition()).filter("boolean"::equals).isPresent()) {
            return Optional.empty();
        }
        return Optional.of(yes.getScope().get() + "." + yes.getNameAsString() + "(" + argument + ")");
    }

    public boolean booleanConversion(MethodCallExpr call) {
        Expression scope = call.getScope().orElseThrow();
        String owner = Nodes.text(scope);
        String name = owner.startsWith("java.lang.") ? owner.substring("java.lang.".length()) : owner;
        boolean knownMethod = switch (name) {
            case "Boolean" -> switch (call.getNameAsString()) {
                case "toString", "valueOf", "hashCode" -> true;
                default -> false;
            };
            case "String" -> "valueOf".equals(call.getNameAsString());
            default -> false;
        };
        if (!knownMethod) {
            return false;
        }
        if (owner.startsWith("java.lang.")) {
            return LocalTypes.findDeclaration(scope, "java").isEmpty();
        }
        return LocalTypes.findDeclaration(scope, name).isEmpty()
                && LibraryTypes.imported(scope, "java.lang." + name, name);
    }

    public Violation report(SourceFile sourceFile, Node node, Expression condition, boolean direct) {
        String replacement = direct ? condition.toString() : "!(" + condition + ")";
        return violation(sourceFile, node,
                "Ветвление возвращает true и false вместо самого условия: это то же самое, что '" + replacement
                        + "', только длиннее; верните условие напрямую");
    }

    // return true; либо { return true; }
    public Optional<Boolean> returnedLiteral(Statement statement) {
        Statement single = statement;
        if (statement.isBlockStmt() && statement.asBlockStmt().getStatements().size() == 1) {
            single = statement.asBlockStmt().getStatement(0);
        }
        if (!single.isReturnStmt()) {
            return Optional.empty();
        }
        return single.asReturnStmt().getExpression().flatMap(this::literal);
    }

    public Optional<Boolean> literal(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        return value.isBooleanLiteralExpr() ? Optional.of(value.asBooleanLiteralExpr().getValue()) : Optional.empty();
    }
}
