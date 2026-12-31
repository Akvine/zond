package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.MapperStatements.Command;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Выбирает команду по статическому получателю и перегрузке до перехода к реализациям интерфейса. */
public final class MapperCalls {
    private final CallGraph graph;
    private final MapperStatements statements;
    private final int targetJava;
    private Map<MethodCallExpr, MethodReferenceExpr> applications;
    private final Map<Expression, Optional<Command>> matches = new IdentityHashMap<>();

    public MapperCalls(CallGraph graph, MapperStatements statements, int targetJava) {
        this.targetJava = targetJava;
        this.graph = graph;
        this.statements = statements;
    }

    public Command find(MethodCallExpr call) {
        if (!statements.candidate(call.getNameAsString())) {
            return null;
        }
        return matches.computeIfAbsent(call, ignored -> Optional.ofNullable(resolve(call))).orElse(null);
    }

    public Command find(MethodReferenceExpr reference) {
        if (!statements.candidate(reference.getIdentifier())) {
            return null;
        }
        return matches.computeIfAbsent(reference, ignored -> Optional.ofNullable(resolve(reference))).orElse(null);
    }

    /** Сохранённая ссылка отправляет запрос в момент применения функции. */
    public Command callback(MethodCallExpr call) {
        if (statements.isEmpty()) {
            return null;
        }
        if (applications == null) {
            applications = new IdentityHashMap<>();
            for (SourceFile source : graph.sources()) {
                for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                    if (find(reference) != null) {
                        for (DataTraversal use : DataCallbacks.applications(reference, targetJava)) {
                            applications.putIfAbsent(use.operation(), reference);
                        }
                    }
                }
            }
        }
        MethodReferenceExpr reference = reference(call);
        return reference == null ? null : find(reference);
    }

    public MethodReferenceExpr reference(MethodCallExpr call) {
        return applications == null ? null : applications.get(call);
    }

    /** Реализация, созданная явно через new и переданная через параметры, не является прокси MyBatis. */
    public boolean possible(Node entry, CallChains.Step last, Node operation) {
        if (!(operation instanceof MethodCallExpr call)) {
            return true;
        }
        MethodReferenceExpr reference = reference(call);
        Expression value = call.getScope().orElse(null);
        if (reference != null) {
            Node binding = LocalTypes.findDeclaration(reference, MethodReferences.receiverName(reference)).orElse(null);
            if (binding instanceof Parameter parameter) {
                value = argument(last, entry, parameter);
                last = last.previous();
            } else {
                return true;
            }
        }
        CallChains.Step step = last;
        while (value != null) {
            value = LocalTypes.initialExpression(value);
            if (value.isObjectCreationExpr() || value.isNullLiteralExpr()) {
                return false;
            }
            if (step == null || !(LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter parameter)) {
                break;
            }
            value = argument(step, entry, parameter);
            step = step.previous();
        }
        return true;
    }

    public static Expression argument(CallChains.Step step, Node entry, Parameter parameter) {
        Node source = step.incoming() == null ? entry : step.incoming();
        if (source instanceof MethodCallExpr call && parameter.getParentNode().orElse(null) == step.method()) {
            int index = step.method().getParameters().indexOf(parameter);
            if (index >= 0 && index < call.getArguments().size() && !parameter.isVarArgs()
                    && !ConstantValues.isReassigned(parameter)) {
                return call.getArgument(index);
            }
        }
        return null;
    }

    public Command resolve(MethodCallExpr call) {
        TypeDeclaration<?> receiver = receiver(call);
        if (!(receiver instanceof ClassOrInterfaceDeclaration type) || !type.isInterface()) {
            return null;
        }
        List<MethodDeclaration> overloads = VisibleMethods.of(type, call.getNameAsString());
        List<MethodDeclaration> methods = graph.choose(call, type, overloads, false);
        return methods.size() == 1 ? statements.resolve(type, methods.getFirst()) : null;
    }

    public TypeDeclaration<?> receiver(MethodCallExpr call) {
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        if (scope == null || scope.isThisExpr()) {
            return ReferenceReceiver.enclosing(call).orElse(null);
        }
        Expression current = LocalTypes.initialExpression(scope);
        if (scope.isNameExpr() && LocalTypes.findDeclaration(scope).filter(VariableDeclarator.class::isInstance)
                .filter(ConstantValues::isReassigned).isPresent()) {
            current = new LocalDefinitions(call).source(scope);
        }
        if (current.isObjectCreationExpr() || current.isNullLiteralExpr()) {
            return null;
        }
        if (current instanceof MethodCallExpr factory && factory.getNameAsString().equals("getMapper")
                && factory.getArguments().size() == 1 && factory.getArgument(0).isClassExpr()
                && factory.getArgument(0).asClassExpr().getType() instanceof ClassOrInterfaceType requested
                && factory.getScope().filter(MapperCalls::myBatisSession).isPresent()) {
            return graph.classes().resolveType(requested).orElse(null);
        }
        TypeDeclaration<?> declared = LibraryTypes.declared(scope)
                .flatMap(type -> ReferenceReceiver.written(type, graph.classes())).orElse(null);
        if (declared != null) {
            return declared;
        }
        return graph.declarationOf(call).flatMap(method -> ReferenceReceiver.enclosing(method))
                .map(owner -> graph.receiverOf(call, owner)).orElse(null);
    }

    public static boolean myBatisSession(Expression receiver) {
        return LibraryTypes.isType(receiver, "org.apache.ibatis.session.SqlSession")
                || LibraryTypes.isType(receiver, "org.mybatis.spring.SqlSessionTemplate");
    }

    public Command resolve(MethodReferenceExpr reference) {
        String receiver = MethodReferences.receiverName(reference);
        if (!receiver.isEmpty() && LocalTypes.findDeclaration(reference, receiver).filter(VariableDeclarator.class::isInstance)
                .map(VariableDeclarator.class::cast).filter(variable -> !ConstantValues.isReassigned(variable))
                .flatMap(VariableDeclarator::getInitializer).map(LocalTypes::initialExpression)
                .filter(value -> value.isObjectCreationExpr() || value.isNullLiteralExpr()).isPresent()) {
            return null;
        }
        TypeDeclaration<?> type = ReferenceReceiver.owner(reference, graph.classes()).orElse(null);
        if (type == null) {
            return null;
        }
        List<MethodDeclaration> declarations = MethodReferences.declarations(reference, type);
        return declarations.size() == 1 ? statements.resolve(type, declarations.getFirst()) : null;
    }
}
