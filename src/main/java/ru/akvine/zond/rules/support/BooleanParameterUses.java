package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.models.SourceFile;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Отличает параметры выбора режима от данных, переданных на запись или связанных по имени. */
public final class BooleanParameterUses {
    private static final Set<String> BINDING = Set.of("RequestParam", "RequestHeader", "PathVariable",
            "RequestBody", "RequestPart", "RequestAttribute", "CookieValue", "Value", "Param", "QueryParam",
            "PathParam", "HeaderParam", "FormParam", "JsonProperty", "GraphQlArgument");
    private static final Set<String> CONDITIONS = Set.of("isTrue", "isFalse", "checkArgument", "checkState", "assertTrue",
            "assertFalse", "require", "requireTrue", "requireFalse");
    private static final Set<String> WRITES = Set.of("setParameter", "addValue", "put", "putValue", "setBoolean");
    private static final int MAX_DEPTH = 6;
    private final Map<Parameter, Boolean> results = new IdentityHashMap<>();
    private final Set<Parameter> visiting = Collections.newSetFromMap(new IdentityHashMap<>());
    private final CallGraph graph;

    public BooleanParameterUses(List<SourceFile> files) {
        this.graph = CallGraph.of(files);
    }

    public boolean isData(MethodDeclaration method, Parameter parameter) {
        return data(method, parameter, MAX_DEPTH);
    }

    private boolean data(MethodDeclaration method, Parameter parameter, int depth) {
        if (Annotations.hasAny(parameter, BINDING)) {
            return true;
        }
        Boolean known = results.get(parameter);
        if (known != null) {
            return known;
        }
        if (depth <= 0 || !visiting.add(parameter)) {
            return false;
        }
        try {
            boolean result = method.getBody().isPresent() ? allUsesAreData(method, parameter, depth)
                    : implementationsUseData(method, parameter, depth);
            if (result || depth == MAX_DEPTH) {
                results.put(parameter, result);
            }
            return result;
        } finally {
            visiting.remove(parameter);
        }
    }

    private boolean implementationsUseData(MethodDeclaration method, Parameter parameter, int depth) {
        int position = method.getParameters().indexOf(parameter);
        List<MethodDeclaration> implementations = graph.overrides(method);
        return position >= 0 && !implementations.isEmpty() && implementations.stream()
                .allMatch(implementation -> data(implementation, implementation.getParameter(position), depth - 1));
    }

    private boolean allUsesAreData(MethodDeclaration method, Parameter parameter, int depth) {
        List<NameExpr> references = method.findAll(NameExpr.class, name ->
                name.getNameAsString().equals(parameter.getNameAsString())
                        && LocalTypes.findDeclaration(name).orElse(null) == parameter);
        return !references.isEmpty() && references.stream().allMatch(use -> dataUse(method, use, depth));
    }

    private boolean dataUse(MethodDeclaration owner, NameExpr use, int depth) {
        Node parent = use.getParentNode().orElse(null);
        if (parent instanceof AssignExpr assignment && assignment.getValue() == use
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN && assignment.getTarget().isFieldAccessExpr()) {
            return !controlsBehavior(assignment.getTarget());
        }
        if (parent instanceof ConditionalExpr choice && choice.getCondition() == use
                && choice.getThenExpr().isLiteralExpr() && choice.getElseExpr().isLiteralExpr()
                && choice.getParentNode().orElse(null) instanceof MethodCallExpr call) {
            return call.getArguments().stream().anyMatch(value -> value == choice);
        }
        if (parent instanceof MethodCallExpr call) {
            return passedAsData(call, use, depth);
        }
        return CONDITIONS.contains(owner.getNameAsString()) && assertion(use);
    }

    private boolean controlsBehavior(Expression target) {
        if (!(LocalTypes.findDeclaration(target).orElse(null) instanceof VariableDeclarator member)
                || member.findAncestor(ClassOrInterfaceDeclaration.class).isEmpty()) {
            return false;
        }
        ClassOrInterfaceDeclaration owner = member.findAncestor(ClassOrInterfaceDeclaration.class).orElseThrow();
        return owner.findAll(IfStmt.class).stream().map(IfStmt::getCondition)
                .anyMatch(condition -> condition.findFirst(Expression.class, use ->
                        (use.isNameExpr() || use.isFieldAccessExpr())
                                && LocalTypes.findDeclaration(use).orElse(null) == member).isPresent());
    }

    private boolean assertion(NameExpr use) {
        Expression condition = use;
        if (use.getParentNode().orElse(null) instanceof UnaryExpr negation
                && negation.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            condition = negation;
        }
        if (!(condition.getParentNode().orElse(null) instanceof IfStmt branch) || branch.getCondition() != condition) {
            return false;
        }
        Statement reject = branch.getThenStmt();
        return reject.isThrowStmt() || reject.isBlockStmt()
                && reject.asBlockStmt().getStatements().getLast().filter(Statement::isThrowStmt).isPresent();
    }

    private boolean passedAsData(MethodCallExpr call, NameExpr use, int depth) {
        int index = -1;
        for (int i = 0; i < call.getArguments().size(); i++) {
            if (call.getArgument(i) == use) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            return false;
        }
        String name = call.getNameAsString();
        if (name.equals("set") && call.getArguments().size() == 1
                && call.getScope().flatMap(LocalTypes::typeOf).filter("AtomicBoolean"::equals).isPresent()) {
            return true;
        }
        if (Loggers.isLogCall(call) || index == 1 && WRITES.contains(name)) {
            return true;
        }
        if (name.equals("valueOf") && MethodCalls.isStaticCallOn(call, "java.lang.String")
                && call.getParentNode().orElse(null) instanceof MethodCallExpr write) {
            return propertyWrite(write);
        }
        MethodDeclaration target = graph.declarationOf(call).orElse(null);
        if (target != null && target.getParameters().size() > index) {
            return data(target, target.getParameter(index), depth - 1);
        }
        return propertyWrite(call);
    }

    private boolean propertyWrite(MethodCallExpr call) {
        String name = call.getNameAsString();
        int prefix = name.startsWith("set") ? 3 : name.startsWith("with") ? 4 : 0;
        return call.getArguments().size() == 1 && prefix > 0 && name.length() > prefix
                && Character.isUpperCase(name.charAt(prefix));
    }
}
