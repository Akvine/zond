package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.ReachingDefinitions;

import java.util.List;
import java.util.function.Predicate;

/** Проверка простых делегатов и значений, переданных на всех установленных путях вызова. */
public final class CallValueContracts {
    private static final int MAX_DEPTH = 4;
    private static final int MAX_TARGETS = 8;
    private final List<SourceFile> files;
    private final Predicate<Expression> knownValue;

    private final String resultType;

    public CallValueContracts(List<SourceFile> files, String resultType, Predicate<Expression> knownValue) {
        this.files = files;
        this.resultType = resultType;
        this.knownValue = knownValue;
    }

    public boolean nonNull(Expression expression) {
        return nonNull(expression, MAX_DEPTH);
    }

    private boolean nonNull(Expression expression, int depth) {
        Expression value = Nodes.unwrap(expression);
        if (knownValue.test(value)) {
            return true;
        }
        if (depth == 0) {
            return false;
        }
        if (value instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null)
                instanceof VariableDeclarator local
                && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
            return BooleanFlow.nonNull(name, item -> nonNull(item, depth - 1));
        }
        if (value instanceof ConditionalExpr choice) {
            return nonNull(choice.getThenExpr(), depth - 1) && nonNull(choice.getElseExpr(), depth - 1);
        }
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        CallGraph graph = CallGraph.of(files);
        if (!graph.isExact(call) && !graph.isInjected(call) && !declaredReceiver(call, graph)) {
            return false;
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        return !targets.isEmpty() && targets.size() <= MAX_TARGETS
                && targets.stream().allMatch(target -> returnsValue(target, depth - 1));
    }

    private boolean declaredReceiver(MethodCallExpr call, CallGraph graph) {
        List<MethodDeclaration> targets = graph.targetsOf(call);
        MethodDeclaration method = graph.declarationOf(call)
                .orElseGet(() -> targets.size() == 1 ? targets.getFirst() : null);
        if (method == null) {
            return false;
        }
        if (call.getScope().isEmpty() && method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type
                && MethodCalls.findCallee(call, type).orElse(null) == method) {
            if (method.isPrivate() && call.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null) == type) {
                return true;
            }
            return method.isStatic() && type.getFullyQualifiedName().filter(name -> call.findCompilationUnit()
                    .stream().flatMap(unit -> unit.getImports().stream())
                    .anyMatch(item -> item.isStatic() && !item.isAsterisk()
                            && item.getNameAsString().equals(name + "." + method.getNameAsString()))).isPresent();
        }
        return call.getScope().flatMap(LocalTypes::typeOf).flatMap(ProjectClasses.of(files)::find)
                .filter(type -> type == method.getParentNode().orElse(null))
                .flatMap(type -> MethodCalls.findCallee(call, type)).filter(found -> found == method).isPresent();
    }

    private boolean returnsValue(MethodDeclaration method, int depth) {
        if (method.getType().isPrimitiveType()) {
            return resultType.equals("Boolean") && method.getType().asString().equals("boolean");
        }
        if (!LocalTypes.typeName(method.getType()).equals(resultType) || method.getBody().isEmpty()) {
            return false;
        }
        List<ReturnStmt> returns = method.findAll(ReturnStmt.class, statement ->
                Nodes.enclosingCallable(statement).orElse(null) == method && !Nodes.isInNestedScope(statement, method));
        return !returns.isEmpty() && returns.stream().allMatch(statement -> statement.getExpression()
                .filter(value -> nonNull(value, depth)).isPresent());
    }

    public boolean suppliedByCallers(NameExpr use) {
        return suppliedByCallers(use, MAX_DEPTH);
    }

    private boolean suppliedByCallers(NameExpr use, int depth) {
        Node origin = LocalTypes.findDeclaration(use).orElse(null);
        if (depth == 0 || !(origin instanceof Parameter parameter)
                || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || !(method.isPrivate() || depth == MAX_DEPTH && method.isProtected())
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || ReachingDefinitions.of(method).definitionsOf(use)
                .filter(definitions -> definitions.size() == 1 && definitions.iterator().next() == parameter).isEmpty()
                || owner.findFirst(MethodReferenceExpr.class,
                reference -> reference.getIdentifier().equals(method.getNameAsString())).isPresent()) {
            return false;
        }
        int index = method.getParameters().indexOf(parameter);
        CallGraph graph = CallGraph.of(files);
        List<CallGraph.Call> callers = graph.callsTo(method);
        if (index < 0 || callers.isEmpty() || callers.size() > MAX_TARGETS) {
            return false;
        }
        for (CallGraph.Call site : callers) {
            if (site.site().getArguments().size() <= index || graph.targetsOf(site.site()).size() != 1) {
                return false;
            }
            Expression argument = site.site().getArgument(index);
            if (!nonNull(argument) && !(argument instanceof NameExpr name
                    && (BooleanFlow.nonNull(name, this::nonNull) || suppliedByCallers(name, depth - 1)))) {
                return false;
            }
        }
        return true;
    }
}
