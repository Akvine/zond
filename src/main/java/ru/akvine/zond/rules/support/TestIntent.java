package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.Statement;

import java.util.Set;
import java.util.regex.Pattern;

public final class TestIntent {
    private static final Set<String> THROWN = Set.of("assertThrows", "assertThrowsExactly", "assertThatThrownBy");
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
        if (!last.isExpressionStmt() || !(last.asExpressionStmt().getExpression() instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("validate") || call.getScope().isEmpty()) {
            return false;
        }
        Node receiver = LocalTypes.findDeclaration(call.getScope().get()).orElse(null);
        if (!(receiver instanceof VariableDeclarator variable) || !variable.getType().isClassOrInterfaceType()
                || classes.resolve(variable.getType().asClassOrInterfaceType())
                .flatMap(type -> MethodCalls.findCallee(call, type))
                .filter(target -> target.getType().isVoidType() && target.getBody().isPresent()).isEmpty()) {
            return false;
        }
        return method.findAncestor(ClassOrInterfaceDeclaration.class).stream()
                .flatMap(owner -> owner.getMethods().stream())
                .filter(other -> other != method && TestClasses.isTestMethod(other) && !JUnitDisabling.disabled(other))
                .flatMap(other -> other.findAll(MethodCallExpr.class).stream())
                .filter(candidate -> candidate.getNameAsString().equals(call.getNameAsString())
                        && candidate.getArguments().size() == call.getArguments().size()
                        && candidate.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == receiver)
                .anyMatch(TestIntent::expectedException);
    }

    private static boolean expectedException(MethodCallExpr call) {
        return call.findAncestor(LambdaExpr.class)
                .filter(lambda -> lambda.getBody().isExpressionStmt()
                        && lambda.getBody().asExpressionStmt().getExpression() == call)
                .flatMap(lambda -> lambda.getParentNode().filter(MethodCallExpr.class::isInstance))
                .map(MethodCallExpr.class::cast).map(MethodCallExpr::getNameAsString).filter(THROWN::contains).isPresent();
    }
}
