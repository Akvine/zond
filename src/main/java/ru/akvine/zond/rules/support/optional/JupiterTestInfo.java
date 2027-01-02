package ru.akvine.zond.rules.support.optional;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.Set;

/** TestInfo в методе теста и в подготовке всего класса передаёт разный контекст. */
public final class JupiterTestInfo {
    private static final String JUPITER = "org.junit.jupiter.api.";
    private static final Set<String> METHODS = Set.of(
            "Test", "RepeatedTest", "TestTemplate", "TestFactory", "BeforeEach", "AfterEach");

    private final JupiterInvocations callbacks;
    private int remaining = 48;

    private JupiterTestInfo(JupiterInvocations callbacks) {
        this.callbacks = callbacks;
    }

    public static boolean hasMethod(MethodCallExpr call, JupiterInvocations callbacks) {
        return call.getNameAsString().equals("getTestMethod") && call.getArguments().isEmpty()
                && call.getScope().isPresent() && new JupiterTestInfo(callbacks).injected(call.getScope().orElseThrow(), 0);
    }

    private boolean injected(Expression value, int depth) {
        if (depth > 5 || --remaining < 0) {
            return false;
        }
        Expression scope = Nodes.unwrap(value);
        Node declaration = LocalTypes.findDeclaration(scope).orElse(null);
        if (!(declaration instanceof Parameter parameter)) {
            return LocalTypes.stableLocal(scope).flatMap(variable -> variable.getInitializer())
                    .filter(source -> injected(source, depth + 1)).isPresent();
        }
        if (!(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || ConstantValues.isReassigned(parameter) || !LibraryTypes.isType(parameter.getType(), JUPITER + "TestInfo")) {
            return false;
        }
        boolean test = perTest(method);
        if (!test && (!method.getAnnotations().isEmpty() || !method.isPrivate() && !callbacks.fixture(method))) {
            return false;
        }
        int slot = method.getParameters().indexOf(parameter);
        List<MethodCallExpr> sites = callbacks.calls(method).orElse(null);
        if (slot < 0 || sites == null || sites.size() > remaining) {
            return false;
        }
        for (MethodCallExpr site : sites) {
            if (site.getArguments().size() <= slot || !injected(site.getArgument(slot), depth + 1)) {
                return false;
            }
        }
        return test || !sites.isEmpty();
    }

    public static boolean perTest(MethodDeclaration method) {
        for (AnnotationExpr annotation : method.getAnnotations()) {
            if (perTest(annotation) || ProjectDeclarations.of(annotation).metaAnnotations(annotation).stream()
                    .anyMatch(JupiterTestInfo::perTest)) {
                return true;
            }
        }
        return false;
    }

    private static boolean perTest(AnnotationExpr annotation) {
        String name = annotation.getName().getIdentifier();
        return METHODS.contains(name) && TestClasses.libraryAnnotation(annotation, JUPITER + name)
                || name.equals("ParameterizedTest") && TestClasses.libraryAnnotation(annotation,
                "org.junit.jupiter.params.ParameterizedTest");
    }
}
