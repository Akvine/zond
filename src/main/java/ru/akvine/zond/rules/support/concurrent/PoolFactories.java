package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Подтверждение контракта статической фабрики по исходному коду, включая декоратор планировщика. */
public final class PoolFactories {
    private static final String JDK = "java.util.concurrent.";
    private final ProjectClasses classes;

    public PoolFactories(ProjectClasses classes) {
        this.classes = classes;
    }

    public ClassOrInterfaceDeclaration ownerOf(MethodCallExpr call) {
        if (call.findCompilationUnit().isEmpty()) {
            return null;
        }
        String scope = call.getScope().map(Object::toString).orElse("");
        if (scope.isEmpty()) {
            ClassOrInterfaceDeclaration self = call.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
            if (self != null && !self.getMethodsByName(call.getNameAsString()).isEmpty()) {
                return self;
            }
        }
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

    public static boolean runnable(Parameter parameter) {
        return "Runnable".equals(LocalTypes.typeName(parameter.getType()));
    }

    public static Expression returned(MethodDeclaration method) {
        return method.getBody().filter(body -> body.getStatements().size() == 1)
                .map(body -> body.getStatement(0)).filter(ReturnStmt.class::isInstance)
                .map(ReturnStmt.class::cast).flatMap(ReturnStmt::getExpression).map(Nodes::unwrap).orElse(null);
    }

    public boolean singleWorker(MethodCallExpr factory, Set<String> submissions) {
        ClassOrInterfaceDeclaration owner = ownerOf(factory);
        if (owner == null || submissions.isEmpty()) {
            return false;
        }
        List<MethodDeclaration> candidates = owner.getMethodsByName(factory.getNameAsString()).stream()
                .filter(MethodDeclaration::isStatic)
                .filter(method -> method.getParameters().size() == factory.getArguments().size()).toList();
        if (candidates.size() != 1) {
            return false;
        }
        Expression result = returned(candidates.getFirst());
        if (immutableSingle(result)) {
            return true;
        }
        if (!(result instanceof ObjectCreationExpr wrapper) || wrapper.getArguments().size() != 1
                || wrapper.getAnonymousClassBody().isPresent() || !serialDelegate(wrapper.getArgument(0))) {
            return false;
        }
        ClassOrInterfaceDeclaration type = classes.resolve(wrapper.getType()).orElse(null);
        if (type == null || type.getConstructors().size() != 1
                || type.findAll(MethodCallExpr.class).stream().anyMatch(call -> Evidence.named(call, "setCorePoolSize"))) {
            return false;
        }
        return submissions.stream().allMatch(name -> delegated(type, name, owner));
    }

    private static boolean immutableSingle(Expression result) {
        return result instanceof MethodCallExpr call
                && Evidence.named(call, "newSingleThreadExecutor", "newSingleThreadScheduledExecutor")
                && MethodCalls.isStaticCallOn(call, JDK + "Executors");
    }

    private static boolean serialDelegate(Expression value) {
        if (immutableSingle(value)) {
            return true;
        }
        if (!(value instanceof ObjectCreationExpr pool) || pool.getAnonymousClassBody().isPresent()
                || pool.getArguments().isEmpty() || ValueOrigins.number(pool.getArgument(0)) != 1) {
            return false;
        }
        String type = pool.getType().getNameAsString();
        return type.equals("ScheduledThreadPoolExecutor") && LibraryTypes.compatible(value, type, JDK + type);
    }

    private static boolean delegated(ClassOrInterfaceDeclaration type, String name, ClassOrInterfaceDeclaration owner) {
        List<MethodDeclaration> methods = type.getMethodsByName(name).stream()
                .filter(method -> !method.getParameters().isEmpty() && runnable(method.getParameter(0))).toList();
        if (methods.size() != 1 || !(returned(methods.getFirst()) instanceof MethodCallExpr forward)
                || !name.equals(forward.getNameAsString()) || forward.getArguments().isEmpty()
                || !(forward.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) instanceof VariableDeclarator field)
                || !(field.getParentNode().orElse(null) instanceof FieldDeclaration declaration)
                || !declaration.isPrivate() || !declaration.isFinal() || declaration.isStatic() || declaration.getParentNode().orElse(null) != type
                || !wired(type.getConstructors().getFirst(), field)) {
            return false;
        }
        Parameter task = methods.getFirst().getParameter(0);
        Expression first = forward.getArgument(0);
        if (LocalTypes.findDeclaration(first).orElse(null) == task) {
            return true;
        }
        if (!(first instanceof MethodCallExpr wrap) || wrap.getScope().isPresent() || wrap.getArguments().size() != 1
                || LocalTypes.findDeclaration(wrap.getArgument(0)).orElse(null) != task) {
            return false;
        }
        String helper = wrap.getNameAsString();
        ClassOrInterfaceDeclaration factory = type.getMethodsByName(helper).isEmpty() ? owner : type;
        if (factory == owner && !Nodes.isInside(type, owner)) {
            return false;
        }
        List<MethodDeclaration> functions = factory.getMethodsByName(helper).stream()
                .filter(method -> method.getParameters().size() == 1 && runnable(method.getParameter(0))).toList();
        return functions.size() == 1 && runsInline(functions.getFirst());
    }

    private static boolean wired(ConstructorDeclaration constructor, VariableDeclarator field) {
        if (constructor.getParameters().size() != 1) {
            return false;
        }
        return constructor.findAll(AssignExpr.class).stream().anyMatch(assignment ->
                assignment.getOperator() == AssignExpr.Operator.ASSIGN
                        && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == field
                        && LocalTypes.findDeclaration(assignment.getValue()).orElse(null) == constructor.getParameter(0));
    }

    private static boolean runsInline(MethodDeclaration wrapper) {
        if (!(returned(wrapper) instanceof LambdaExpr function)) {
            return false;
        }
        Parameter param = wrapper.getParameter(0);
        List<NameExpr> uses = function.findAll(NameExpr.class).stream()
                .filter(name -> LocalTypes.findDeclaration(name).orElse(null) == param).toList();
        return uses.size() == 1 && uses.getFirst().getParentNode().orElse(null) instanceof MethodCallExpr invoke
                && Evidence.named(invoke, "run") && invoke.getArguments().isEmpty()
                && invoke.getScope().orElse(null) == uses.getFirst() && !Nodes.isInNestedScope(invoke, function);
    }
}
