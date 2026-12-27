package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class TestIntent {
    private static final Set<String> THROWN = Set.of("assertThrows", "assertThrowsExactly", "assertThatThrownBy");
    private static final Pattern CONSTRUCTION = Pattern.compile(
            "(?i)(canBe(Created|Constructed|Instantiated)|construct(or|ion).*Succeeds|(?:Ctor|Constructor).*IsOk)$");
    private static final Pattern REPETITION = Pattern.compile("(?i)(Twice|Repeatedly|Idempoten|MultipleTimes)");
    private static final Pattern EXPECTS_SUCCESS = Pattern.compile(
            "(?iu)(does not throw|without (an? )?(exception|error)|no exception|не (долж(ен|на|но) )?"
                    + "(привод(ит|ят|ить) к ошиб|пада(ет|ют|ть)|выбрасыва(ет|ют|ть) исключ)|без исключения)");

    private TestIntent() {
    }

    public static boolean expectsSuccess(MethodDeclaration method, ProjectClasses classes) {
        if (method.getBody().filter(body -> !body.getStatements().isEmpty()).isEmpty()) {
            return false;
        }
        if (Annotations.find(method, "DisplayName")
                .map(display -> AnnotationValues.expressions(display, Set.of("value")).stream()
                        .filter(value -> value.isStringLiteralExpr())
                        .anyMatch(value -> EXPECTS_SUCCESS.matcher(value.asStringLiteralExpr().asString()).find())).orElse(false)) {
            return true;
        }
        Statement last = method.getBody().get().getStatements().getLast().orElseThrow();
        if (!last.isExpressionStmt()) {
            return false;
        }
        Expression action = last.asExpressionStmt().getExpression();
        if (action instanceof ObjectCreationExpr && method.getBody().get().getStatements().size() == 1) {
            return CONSTRUCTION.matcher(method.getNameAsString()).find();
        }
        if (!(action instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return false;
        }
        String operation = call.getNameAsString();
        boolean validate = operation.equals("validate") || operation.matches("validate[A-Z].*");
        boolean repeated = repeatedCall(method, call);
        if (!validate && !repeated) {
            return false;
        }
        Node receiver = LocalTypes.findDeclaration(call.getScope().get()).orElse(null);
        if (!(receiver instanceof VariableDeclarator variable) || !variable.getType().isClassOrInterfaceType()
                || !voidAction(call, variable, classes)) {
            return false;
        }
        ClassOrInterfaceDeclaration owner = method.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null) {
            return false;
        }
        for (MethodDeclaration other : owner.getMethods()) {
            if (other != method && TestClasses.isTestMethod(other) && !JUnitDisabling.disabled(other)
                    && rejects(other, call, receiver)) {
                return true;
            }
        }
        return false;
    }

    private static boolean repeatedCall(MethodDeclaration method, MethodCallExpr call) {
        if (!call.getArguments().isEmpty() || method.getBody().isEmpty()) {
            return false;
        }
        BlockStmt body = method.getBody().get();
        int count = body.getStatements().size();
        if (count < 2 || !body.getStatement(count - 2).isExpressionStmt()) {
            return false;
        }
        return call.equals(body.getStatement(count - 2).asExpressionStmt().getExpression())
                && REPETITION.matcher(method.getNameAsString()).find();
    }

    private static boolean voidAction(MethodCallExpr call, VariableDeclarator receiver, ProjectClasses classes) {
        ClassOrInterfaceDeclaration type = classes.resolve(receiver.getType().asClassOrInterfaceType()).orElse(null);
        if (type == null) {
            return false;
        }
        List<TypeDeclaration<?>> owners = new ArrayList<>();
        owners.add(type);
        owners.addAll(ProjectDeclarations.of(type).ancestors(type));
        for (TypeDeclaration<?> owner : owners) {
            if (DeclaredMembers.of(owner).methods(call.getNameAsString()).isEmpty()) {
                continue;
            }
            return MethodCalls.findCallee(call, owner)
                    .filter(target -> target.getType().isVoidType() && target.getBody().isPresent()).isPresent();
        }
        return false;
    }

    private static boolean rejects(MethodDeclaration test, MethodCallExpr call, Node receiver) {
        for (MethodCallExpr candidate : test.findAll(MethodCallExpr.class)) {
            if (candidate.getNameAsString().equals(call.getNameAsString())
                    && candidate.getArguments().size() == call.getArguments().size()
                    && candidate.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == receiver
                    && expectedException(candidate)) {
                return true;
            }
        }
        if (!call.getArguments().isEmpty()) {
            return false;
        }
        for (MethodReferenceExpr reference : test.findAll(MethodReferenceExpr.class)) {
            if (reference.getIdentifier().equals(call.getNameAsString()) && exceptionArgument(reference)
                    && referenceTarget(reference) == receiver) {
                return true;
            }
        }
        return false;
    }

    private static Node referenceTarget(MethodReferenceExpr reference) {
        Expression scope = reference.getScope();
        if (scope.isTypeExpr() && scope.asTypeExpr().getType().isClassOrInterfaceType()) {
            return LocalTypes.findDeclaration(reference, scope.asTypeExpr().getType().asClassOrInterfaceType()
                    .getNameAsString()).orElse(null);
        }
        return LocalTypes.findDeclaration(scope).orElse(null);
    }

    private static boolean expectedException(MethodCallExpr call) {
        return call.findAncestor(LambdaExpr.class)
                .filter(lambda -> lambda.getBody().isExpressionStmt()
                        && lambda.getBody().asExpressionStmt().getExpression() == call)
                .filter(TestIntent::exceptionArgument).isPresent();
    }

    private static boolean exceptionArgument(Expression expression) {
        if (!(expression.getParentNode().orElse(null) instanceof MethodCallExpr assertion)) {
            return false;
        }
        String name = assertion.getNameAsString();
        if (THROWN.contains(name)) {
            int index = name.equals("assertThatThrownBy") ? 0 : 1;
            return assertion.getArguments().size() > index && assertion.getArgument(index) == expression;
        }
        if (!name.equals("isThrownBy") || assertion.getArguments().size() != 1) {
            return false;
        }
        return assertion.getScope().filter(Expression::isMethodCallExpr).map(Expression::asMethodCallExpr)
                .map(MethodCallExpr::getNameAsString)
                .filter(factory -> factory.startsWith("assertThat") && (factory.endsWith("Exception")
                        || factory.equals("assertThatExceptionOfType") || factory.equals("assertThatThrowableOfType")))
                .isPresent();
    }
}
