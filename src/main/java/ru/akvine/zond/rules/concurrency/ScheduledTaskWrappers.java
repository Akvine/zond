package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Фабрика планировщика может устанавливать собственный обработчик ошибок для каждого Runnable. */
public final class ScheduledTaskWrappers {
    private static final Set<String> CATCH_ALL = Set.of("Exception", "RuntimeException", "Throwable");
    private final ProjectClasses classes;

    public ScheduledTaskWrappers(ProjectClasses classes) {
        this.classes = classes;
    }

    public boolean protects(MethodCallExpr schedule) {
        if (schedule.getArguments().size() != 4) {
            return false;
        }
        Expression scope = schedule.getScope().orElse(null);
        Expression value = scope instanceof MethodCallExpr ? scope : origin(scope);
        if (!(value instanceof MethodCallExpr factory)) {
            return false;
        }
        ClassOrInterfaceDeclaration owner = ownerOf(factory);
        if (owner == null) {
            return false;
        }
        List<MethodDeclaration> factories = owner.getMethodsByName(factory.getNameAsString()).stream()
                .filter(MethodDeclaration::isStatic)
                .filter(method -> method.getParameters().size() == factory.getArguments().size()).toList();
        if (factories.size() != 1 || !(returned(factories.getFirst()) instanceof ObjectCreationExpr wrapper)
                || wrapper.getAnonymousClassBody().isPresent()) {
            return false;
        }
        return classes.resolve(wrapper.getType()).filter(type -> delegatesSafely(type, schedule, owner)).isPresent();
    }

    private Expression origin(Expression scope) {
        if (scope == null || !(LocalTypes.findDeclaration(scope).orElse(null) instanceof VariableDeclarator variable)) {
            return null;
        }
        if (!(variable.getParentNode().orElse(null) instanceof FieldDeclaration field)) {
            return LocalTypes.stableLocal(scope).flatMap(VariableDeclarator::getInitializer).orElse(null);
        }
        if (!field.isFinal() || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type)) {
            return null;
        }
        List<Expression> writes = new ArrayList<>();
        variable.getInitializer().ifPresent(writes::add);
        type.findAll(AssignExpr.class).stream().filter(write ->
                LocalTypes.findDeclaration(write.getTarget()).orElse(null) == variable)
                .map(AssignExpr::getValue).forEach(writes::add);
        return writes.size() == 1 ? writes.getFirst() : null;
    }

    private ClassOrInterfaceDeclaration ownerOf(MethodCallExpr call) {
        if (call.findCompilationUnit().isEmpty()) {
            return null;
        }
        String scope = call.getScope().map(Object::toString).orElse("");
        List<String> candidates = new ArrayList<>();
        for (ImportDeclaration item : call.findCompilationUnit().get().getImports()) {
            String name = item.getNameAsString();
            if (scope.isEmpty() && item.isStatic() && !item.isAsterisk() && name.endsWith("." + call.getNameAsString())) {
                candidates.add(name.substring(0, name.lastIndexOf('.')));
            }
            if (!scope.isEmpty() && !item.isStatic() && name.endsWith("." + scope)) {
                candidates.add(name);
            }
        }
        if (candidates.size() != 1) {
            return null;
        }
        String qualified = candidates.getFirst();
        return classes.find(qualified.substring(qualified.lastIndexOf('.') + 1))
                .filter(type -> type.getFullyQualifiedName().filter(qualified::equals).isPresent()).orElse(null);
    }

    private boolean delegatesSafely(ClassOrInterfaceDeclaration wrapper, MethodCallExpr schedule,
                                    ClassOrInterfaceDeclaration factory) {
        String method = schedule.getNameAsString();
        List<MethodDeclaration> overrides = wrapper.getMethodsByName(method).stream()
                .filter(target -> target.getParameters().size() == 4 && runnable(target.getParameter(0))).toList();
        if (overrides.size() != 1 || !(returned(overrides.getFirst()) instanceof MethodCallExpr delegate)
                || !method.equals(delegate.getNameAsString()) || delegate.getArguments().size() != 4
                || !(delegate.getArgument(0) instanceof MethodCallExpr wrap) || wrap.getArguments().size() != 1
                || LocalTypes.findDeclaration(wrap.getArgument(0)).orElse(null) != overrides.getFirst().getParameter(0)) {
            return false;
        }
        if (wrap.getScope().isPresent() || !Nodes.isInside(wrapper, factory)) {
            return false;
        }
        String name = wrap.getNameAsString();
        ClassOrInterfaceDeclaration owner = wrapper.getMethodsByName(name).isEmpty() ? factory : wrapper;
        List<MethodDeclaration> helpers = owner.getMethodsByName(name).stream()
                .filter(helper -> helper.getParameters().size() == 1 && runnable(helper.getParameter(0))).toList();
        return helpers.size() == 1 && protectsRun(helpers.getFirst());
    }

    private boolean runnable(Parameter parameter) {
        return "Runnable".equals(LocalTypes.typeName(parameter.getType()));
    }

    private Expression returned(MethodDeclaration method) {
        return method.getBody().filter(body -> body.getStatements().size() == 1)
                .map(body -> body.getStatement(0)).filter(ReturnStmt.class::isInstance)
                .map(ReturnStmt.class::cast).flatMap(ReturnStmt::getExpression).map(Nodes::unwrap).orElse(null);
    }

    private boolean protectsRun(MethodDeclaration helper) {
        if (!(returned(helper) instanceof LambdaExpr task) || !(task.getBody() instanceof BlockStmt block)
                || block.getStatements().size() != 1 || !(block.getStatement(0) instanceof TryStmt attempt)
                || attempt.getFinallyBlock().isPresent() || attempt.getCatchClauses().size() != 1
                || !CATCH_ALL.contains(LocalTypes.typeName(attempt.getCatchClauses().get(0).getParameter().getType()))
                || attempt.getCatchClauses().get(0).getBody().findFirst(ThrowStmt.class).isPresent()) {
            return false;
        }
        return attempt.getTryBlock().findFirst(MethodCallExpr.class, run -> run.getNameAsString().equals("run")
                && run.getArguments().isEmpty()
                && run.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == helper.getParameter(0)).isPresent();
    }
}
