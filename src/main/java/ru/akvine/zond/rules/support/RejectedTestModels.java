package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;

import java.util.List;
import java.util.Set;

/** Тест проверяет отказ маппера на заведомо некорректном вложенном классе. */
public final class RejectedTestModels {
    private static final Set<String> EXPECTED_FAILURE = Set.of(
            "assertThrows", "assertThrowsExactly", "assertThatThrownBy");

    private RejectedTestModels() {
    }

    public static boolean onlyInNegativeAssertions(SourceFile file, ClassOrInterfaceDeclaration type) {
        if (!type.isNestedType() || type.isPublic() || !TestClasses.isFixture(file, type)) {
            return false;
        }
        List<ClassOrInterfaceType> uses = file.nodesOf(ClassOrInterfaceType.class).stream()
                .filter(name -> name.getNameAsString().equals(type.getNameAsString())).toList();
        return !uses.isEmpty() && uses.stream().allMatch(RejectedTestModels::expectedFailure);
    }

    private static boolean expectedFailure(ClassOrInterfaceType usage) {
        if (!(usage.getParentNode().orElse(null) instanceof ClassExpr)
                || !(Nodes.enclosingCallable(usage).orElse(null) instanceof MethodDeclaration method)
                || !TestClasses.isTestMethod(method)) {
            return false;
        }
        for (Node scope = usage; scope != null && scope != method; scope = scope.getParentNode().orElse(null)) {
            if (scope instanceof LambdaExpr lambda && lambda.getParentNode().orElse(null) instanceof MethodCallExpr call
                    && EXPECTED_FAILURE.contains(call.getNameAsString()) && !Types.isDeclaredInProject(call)) {
                return call.getArguments().size() > 0 && (call.getNameAsString().equals("assertThatThrownBy")
                        ? call.getArgument(0) == lambda : call.getArguments().size() >= 2 && call.getArgument(1) == lambda);
            }
        }
        return false;
    }
}
