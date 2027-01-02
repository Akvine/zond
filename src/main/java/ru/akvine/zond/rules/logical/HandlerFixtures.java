package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

/** В тестах MVC и WebFlux можно зарегистрировать конкретный метод через HandlerMethod без @RequestMapping. */
public final class HandlerFixtures {
    private static final String HANDLER = "org.springframework.web.method.HandlerMethod";

    private HandlerFixtures() {
    }

    public static boolean selected(ClassOrInterfaceDeclaration controller, MethodDeclaration method) {
        TypeDeclaration<?> fixture = controller.findAncestor(TypeDeclaration.class).orElse(null);
        return fixture != null && fixture.findFirst(MethodCallExpr.class, call ->
                call.getArguments().size() == 2 && call.getArgument(1) instanceof LambdaExpr lambda
                && lambda.getParameters().size() == 1 && lambda.getExpressionBody().orElse(null) instanceof MethodCallExpr invocation
                && invocation.getNameAsString().equals(method.getNameAsString())
                && invocation.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == lambda.getParameter(0)
                && call.getArgument(0) instanceof ObjectCreationExpr object
                && ProjectDeclarations.of(object).writtenType(object.getType()).orElse(null) == controller
                && MethodCalls.findCallee(invocation, controller).orElse(null) == method
                && buildsHandler(call)).isPresent();
    }

    public static boolean buildsHandler(MethodCallExpr call) {
        MethodDeclaration helper = CallFrame.declared(call);
        if (helper == null || helper.getParameters().size() != 2 || !CallFrame.fixed(helper)
                || helper.getType().toClassOrInterfaceType().map(LibraryTypes::qualifiedName)
                .filter(HANDLER::equals).isEmpty()) {
            return false;
        }
        for (ObjectCreationExpr creation : helper.findAll(ObjectCreationExpr.class)) {
            if (creation.getArguments().size() != 2 || !LibraryTypes.qualifiedName(creation.getType()).equals(HANDLER)
                    || LocalTypes.findDeclaration(creation.getArgument(0)).orElse(null) != helper.getParameter(0)
                    || !(creation.getParentNode().orElse(null) instanceof MethodCallExpr flags)
                    || !flags.getNameAsString().equals("createWithValidateFlags")
                    || !flags.getArguments().isEmpty() || !(flags.getParentNode().orElse(null) instanceof ReturnStmt)) {
                continue;
            }
            Expression value = LocalTypes.initialExpression(creation.getArgument(1));
            if (value instanceof MethodCallExpr result && result.getNameAsString().equals("method")
                    && result.getScope().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr mock
                    && mock.getNameAsString().equals("mockCall") && mock.getArguments().size() == 1
                    && LocalTypes.findDeclaration(mock.getArgument(0)).orElse(null) == helper.getParameter(1)
                    && mock.getScope().orElse(null) instanceof MethodCallExpr on && on.getNameAsString().equals("on")
                    && on.findFirst(MethodCallExpr.class, get -> get.getNameAsString().equals("getClass")
                    && get.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == helper.getParameter(0)).isPresent()) {
                return true;
            }
        }
        return false;
    }
}
