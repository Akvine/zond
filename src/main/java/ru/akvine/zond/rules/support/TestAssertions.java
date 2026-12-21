package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Set;

public final class TestAssertions {
    private static final Set<String> OWNERS = Set.of("Assert", "Assertions", "AssertionsForClassTypes",
            "AssertionsForInterfaceTypes", "BDDAssertions", "Truth", "TestCase");

    private TestAssertions() {
    }

    public static boolean libraryCall(MethodCallExpr call) {
        if (Types.isDeclaredInProject(call)) {
            return false;
        }
        Expression scope = call.getScope().orElse(null);
        if (scope != null && !scope.isThisExpr()) {
            return OWNERS.contains(MethodCalls.receiverName(scope))
                    || call.getNameAsString().startsWith("assertThat") && softAssertions(scope);
        }
        TypeDeclaration<?> owner = call.findAncestor(TypeDeclaration.class).orElse(null);
        if (owner == null) {
            return true;
        }
        for (MethodDeclaration candidate : owner.getMethodsByName(call.getNameAsString())) {
            if (MethodCalls.matches(candidate, call)) {
                return false;
            }
        }
        return call.getScope().isEmpty();
    }

    private static boolean softAssertions(Expression receiver) {
        return LocalTypes.typeOf(receiver).filter(type -> type.endsWith("SoftAssertions")).isPresent();
    }
}
