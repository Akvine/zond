package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.BooleanAssumptions;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DecimalSizeChecks;
import ru.akvine.zond.rules.support.FullMatchChecks;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.RegexFacts;

import java.util.Optional;

/** Передаёт доказанную полную проверку строки на вход вызываемого метода без выполнения регулярного выражения. */
public record MatchedText(Parameter input, String pattern, RegexFacts.Facts facts) {
    public static void propagate(MethodCallExpr call, MethodDeclaration target, ArgumentFacts arguments) {
        if (call.getArguments().size() != 1 || target.getBody().isEmpty()
                || target.getBody().get().getStatements().isEmpty()) {
            return;
        }
        Expression test = initialCondition(target.getBody().get().getStatement(0));
        if (test == null || !test.isNameExpr() && test.findFirst(MethodCallExpr.class).isEmpty()) {
            return;
        }
        Parameter input = target.getParameter(0);
        if (input.isVarArgs() || !LibraryTypes.isType(input.getType(), "java.lang.String")
                || ConstantValues.isReassigned(input)) {
            return;
        }
        Expression actual = call.getArgument(0);
        for (boolean outcome : new boolean[]{false, true}) {
            if (DecimalSizeChecks.provenPattern(actual, call, pattern -> RegexFacts.analyze(pattern, '\0')
                    .map(facts -> new MatchedText(input, pattern, facts).proves(test, outcome)).orElse(false))) {
                arguments.assume(test, outcome);
                return;
            }
        }
    }

    public static Expression initialCondition(Statement first) {
        if (first instanceof IfStmt branch) {
            return branch.getCondition();
        }
        if (first instanceof ReturnStmt result
                && result.getExpression().map(Nodes::unwrap).orElse(null) instanceof ConditionalExpr choice) {
            return choice.getCondition();
        }
        return null;
    }

    public boolean proves(Expression test, boolean expected) {
        return new BooleanAssumptions(this::known).condition(test).filter(value -> value == expected).isPresent();
    }

    public Optional<Boolean> known(Expression test) {
        if (test instanceof MethodCallExpr call) {
            if (FullMatchChecks.matchingPattern(call, input, true)
                    .filter(regex -> body(regex).equals(body(pattern))).isPresent()) {
                return Optional.of(true);
            }
            String name = call.getNameAsString();
            boolean sameArgument = call.getArguments().size() == 1 && same(call.getArgument(0));
            if ((name.equals("isEmpty") && facts.length() > 0 || name.equals("isBlank") && facts.requiresDigit())
                    && (call.getArguments().isEmpty() && call.getScope().filter(this::same).isPresent()
                    || sameArgument && LibrarySymbols.qualified(call, "org.apache.commons.lang3.StringUtils"))) {
                return Optional.of(false);
            }
            if (sameArgument && (name.equals("isNull") || name.equals("nonNull"))
                    && LibrarySymbols.on(call, "java.util.Objects")) {
                return Optional.of(name.equals("nonNull"));
            }
        }
        if (test instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.EQUALS
                || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)
                && (checksNull(binary.getLeft(), binary.getRight()) || checksNull(binary.getRight(), binary.getLeft()))) {
            return Optional.of(binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS);
        }
        return Optional.empty();
    }

    public boolean checksNull(Expression variable, Expression other) {
        return Nodes.unwrap(other).isNullLiteralExpr() && same(variable);
    }

    public boolean same(Expression value) {
        return LocalTypes.findDeclaration(value).orElse(null) == input;
    }

    public static String body(String pattern) {
        int begin = pattern.startsWith("^") ? 1 : 0;
        int end = pattern.endsWith("$") && !pattern.endsWith("\\$") ? pattern.length() - 1 : pattern.length();
        return pattern.substring(begin, end);
    }
}
