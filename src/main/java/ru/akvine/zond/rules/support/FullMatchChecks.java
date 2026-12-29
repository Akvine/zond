package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.Optional;
import java.util.function.Predicate;

/** Полная проверка исходной строки через matches, включая вспомогательный метод с одним return. */
public record FullMatchChecks(Predicate<String> proof, boolean asciiDigitsOnly) {
    public FullMatchChecks(Predicate<String> proof) {
        this(proof, false);
    }

    public boolean proven(Node site, Node declared) {
        return Guards.isProven(site, (condition, truth) -> truth && condition instanceof MethodCallExpr call
                && (check(call, declared) || validator(call, declared)), call -> false);
    }

    private boolean validator(MethodCallExpr call, Node declared) {
        if (call.getArguments().size() != 1 || LocalTypes.findDeclaration(call.getArgument(0)).orElse(null) != declared
                || call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()) {
            return false;
        }
        MethodDeclaration method = call.findAncestor(ClassOrInterfaceDeclaration.class)
                .flatMap(owner -> MethodCalls.findCallee(call, owner)).orElse(null);
        if (method == null || method.getParameters().size() != 1 || method.getBody().isEmpty()
                || ConstantValues.isReassigned(method.getParameter(0))
                || !staticallyBound(method)
                || method.getBody().get().getStatements().size() != 1
                || !(method.getBody().get().getStatement(0) instanceof ReturnStmt result)) {
            return false;
        }
        return result.getExpression().filter(expression -> Guards.implies(expression, true,
                (test, truth) -> truth && test instanceof MethodCallExpr match
                        && check(match, method.getParameter(0)))).isPresent();
    }

    private boolean staticallyBound(MethodDeclaration method) {
        return method.isPrivate() || method.isFinal() || method.isStatic()
                || method.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(ClassOrInterfaceDeclaration::isFinal).isPresent();
    }

    private boolean check(MethodCallExpr call, Node expected) {
        return matchingPattern(call, expected, asciiDigitsOnly).filter(proof).isPresent();
    }

    public static Optional<String> matchingPattern(MethodCallExpr call, Node expected, boolean asciiDigitsOnly) {
        if (!call.getNameAsString().equals("matches")) {
            return Optional.empty();
        }
        if (call.getArguments().size() == 1 && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == expected) {
            return string(call.getArgument(0));
        } else if (call.getArguments().isEmpty() && call.getScope().orElse(null) instanceof MethodCallExpr matcher
                && matcher.getNameAsString().equals("matcher") && matcher.getArguments().size() == 1
                && LocalTypes.findDeclaration(matcher.getArgument(0)).orElse(null) == expected) {
            return matcher.getScope().flatMap(receiver -> pattern(receiver, asciiDigitsOnly));
        }
        return Optional.empty();
    }

    public static Optional<String> pattern(Expression receiver) {
        return pattern(receiver, false);
    }

    public static Optional<String> asciiPattern(Expression receiver) {
        return pattern(receiver, true);
    }

    private static Optional<String> pattern(Expression receiver, boolean asciiDigitsOnly) {
        Expression source = receiver;
        if (LocalTypes.findDeclaration(receiver).orElse(null) instanceof VariableDeclarator variable) {
            if (variable.getParentNode().orElse(null) instanceof FieldDeclaration field) {
                if (!field.isFinal() && (!field.isPrivate() || field.findCompilationUnit().isEmpty()
                        || field.findCompilationUnit().get().findFirst(AssignExpr.class,
                        write -> LocalTypes.findDeclaration(write.getTarget()).orElse(null) == variable).isPresent())) {
                    return Optional.empty();
                }
            } else if (ConstantValues.isReassigned(variable)) {
                return Optional.empty();
            }
            source = variable.getInitializer().orElse(null);
        }
        if (!(source instanceof MethodCallExpr compile) || !compile.getNameAsString().equals("compile")
                || !MethodCalls.isStaticCallOn(compile, "java.util.regex.Pattern") || compile.getArguments().isEmpty()
                || compile.getArguments().size() == 2 && (asciiDigitsOnly || !compile.getArgument(1).toString().equals("Pattern.UNICODE_CHARACTER_CLASS"))) {
            return Optional.empty();
        }
        return string(compile.getArgument(0));
    }

    public static Optional<String> string(Expression value) {
        return ConstantValues.evaluate(value).filter(String.class::isInstance).map(String.class::cast);
    }
}
