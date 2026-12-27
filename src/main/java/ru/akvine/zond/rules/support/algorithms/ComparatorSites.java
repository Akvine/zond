package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.types.ResolvedType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.List;
import java.util.Set;

/** Целевой тип лямбды и контракт compare/compareTo общие для проверок арифметики и порядка. */
public final class ComparatorSites {
    private static final Set<String> CONSUMERS = Set.of(
            "sort", "sorted", "max", "min", "thenComparing", "parallelSort", "binarySearch", "maxBy", "minBy",
            "comparing", "comparingByKey", "comparingByValue", "reverseOrder", "nullsFirst", "nullsLast");
    private static final Set<String> ORDERED = Set.of("TreeSet", "TreeMap", "PriorityQueue", "ConcurrentSkipListSet",
            "ConcurrentSkipListMap", "PriorityBlockingQueue");

    private ComparatorSites() {
    }

    public static boolean method(MethodDeclaration method) {
        if (!method.getType().asString().equals("int")) {
            return false;
        }
        int count = method.getParameters().size();
        return count == 2 && method.getNameAsString().equals("compare")
                || count == 1 && method.getNameAsString().equals("compareTo");
    }

    public static boolean implementsOrdering(MethodDeclaration method) {
        if (method.isAnnotationPresent("Override")) {
            return true;
        }
        if (method.getParentNode().orElse(null) instanceof ObjectCreationExpr anonymous) {
            return comparator(anonymous.getType()) || anonymous.getType().getNameAsString().equals("Comparable");
        }
        if (!(method.getParentNode().orElse(null) instanceof TypeDeclaration<?> type)) {
            return false;
        }
        return ProjectDeclarations.declaredParents(type).stream().anyMatch(parent ->
                comparator(parent) || parent.getNameAsString().equals("Comparable")
                        && LibraryTypes.isType(parent, "java.lang.Comparable"));
    }

    public static List<Expression> results(Node owner) {
        if (owner instanceof LambdaExpr lambda && lambda.getExpressionBody().isPresent()) {
            return List.of(lambda.getExpressionBody().get());
        }
        return owner.findAll(ReturnStmt.class).stream()
                .filter(statement -> !Nodes.isInNestedScope(statement, owner))
                .flatMap(statement -> statement.getExpression().stream()).toList();
    }

    public static boolean lambda(LambdaExpr lambda) {
        return lambda.getParameters().size() == 2 && (targetType(lambda) != null || consumer(lambda));
    }

    /** Выводим тип элемента из места назначения, включая new TreeSet<>(...) и thenComparing. */
    public static String elementType(LambdaExpr lambda) {
        Type declared = targetType(lambda);
        if (declared != null) {
            return argumentType(declared);
        }
        Expression argument = target(lambda);
        Node parent = argument.getParentNode().orElse(null);
        if (parent instanceof ObjectCreationExpr creation && ORDERED.contains(creation.getType().getNameAsString())) {
            String written = argumentType(creation.getType());
            return written.isEmpty() ? assignedElement(creation) : written;
        }
        if (!(parent instanceof MethodCallExpr call)) {
            return "";
        }
        if (call.getArguments().size() == 2 && call.getArgument(1) == argument
                && (call.getNameAsString().equals("comparing") || call.getNameAsString().equals("thenComparing"))
                && call.getArgument(0) instanceof LambdaExpr key && key.getExpressionBody().isPresent()) {
            return LocalTypes.typeOf(key.getExpressionBody().get()).orElse("");
        }
        if (call.getNameAsString().equals("comparingByKey") || call.getNameAsString().equals("comparingByValue")) {
            int position = call.getNameAsString().equals("comparingByKey") ? 0 : 1;
            Type assigned = assignment(call);
            if (assigned == null) {
                return "";
            }
            return LibraryTypes.argument(assigned, 0).flatMap(entry -> LibraryTypes.argument(entry, position))
                    .map(LocalTypes::typeName).orElse("");
        }
        if (call.getNameAsString().equals("thenComparing") || call.getNameAsString().equals("nullsFirst")
                || call.getNameAsString().equals("nullsLast") || call.getNameAsString().equals("reverseOrder")) {
            return assignedElement(call);
        }
        return "";
    }

    private static String assignedElement(Expression operation) {
        Type type = assignment(operation);
        return type == null ? "" : argumentType(type);
    }

    private static Type assignment(Expression operation) {
        Node parent = operation.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator variable) {
            return variable.getType();
        }
        if (parent instanceof ReturnStmt result) {
            return result.findAncestor(MethodDeclaration.class).map(MethodDeclaration::getType).orElse(null);
        }
        if (parent instanceof AssignExpr assignment) {
            return LibraryTypes.declared(assignment.getTarget()).orElse(null);
        }
        return null;
    }

    private static String argumentType(Type type) {
        Type argument = LibraryTypes.argument(type, 0).orElse(null);
        if (argument != null && argument.isWildcardType()) {
            argument = argument.asWildcardType().getSuperType().orElse(null);
        }
        return argument == null ? "" : LocalTypes.typeName(argument);
    }

    private static Type targetType(LambdaExpr lambda) {
        Node parent = target(lambda).getParentNode().orElse(null);
        Type type;
        if (parent instanceof VariableDeclarator variable) {
            type = variable.getType();
        } else if (parent instanceof AssignExpr assignment) {
            type = LibraryTypes.declared(assignment.getTarget()).orElse(null);
        } else if (parent instanceof CastExpr cast) {
            type = cast.getType();
        } else if (parent instanceof ReturnStmt result) {
            type = result.findAncestor(MethodDeclaration.class)
                    .filter(method -> !Nodes.isInNestedScope(result, method)).map(MethodDeclaration::getType).orElse(null);
        } else if (parent instanceof MethodCallExpr call) {
            int index = argumentIndex(call, target(lambda));
            return formal(call, index);
        } else {
            return null;
        }
        return comparator(type) ? type : null;
    }

    private static Expression target(LambdaExpr lambda) {
        Expression current = lambda;
        while (current.getParentNode().orElse(null) instanceof EnclosedExpr
                || current.getParentNode().orElse(null) instanceof ConditionalExpr) {
            current = (Expression) current.getParentNode().orElseThrow();
        }
        return current;
    }

    private static boolean consumer(LambdaExpr lambda) {
        Expression argument = target(lambda);
        Node parent = argument.getParentNode().orElse(null);
        if (parent instanceof ObjectCreationExpr creation) {
            String name = creation.getType().getNameAsString();
            String owner = name.startsWith("Concurrent") || name.equals("PriorityBlockingQueue")
                    ? "java.util.concurrent." : "java.util.";
            return ORDERED.contains(name) && LibraryTypes.compatible(creation, name, owner + name);
        }
        if (!(parent instanceof MethodCallExpr call)) {
            return false;
        }
        int index = argumentIndex(call, argument);
        if (index < 0 || Types.declaration(call).isPresent()) {
            return false;
        }
        Boolean resolved = resolvedArgument(call, index);
        if (resolved != null) {
            return resolved;
        }
        if (call.getScope().isEmpty() && call.findAncestor(TypeDeclaration.class)
                .filter(type -> !type.getMethodsByName(call.getNameAsString()).isEmpty()).isPresent()) {
            return false;
        }
        return index == call.getArguments().size() - 1 && CONSUMERS.contains(call.getNameAsString());
    }

    private static int argumentIndex(MethodCallExpr call, Expression argument) {
        for (int i = 0; i < call.getArguments().size(); i++) {
            if (call.getArgument(i) == argument) {
                return i;
            }
        }
        return -1;
    }

    private static Type formal(MethodCallExpr call, int index) {
        if (index < 0) {
            return null;
        }
        MethodDeclaration declaration = Types.declaration(call).orElse(null);
        if (declaration == null && call.getScope().isEmpty()
                && call.findAncestor(TypeDeclaration.class).isPresent()) {
            TypeDeclaration<?> owner = call.findAncestor(TypeDeclaration.class).orElseThrow();
            List<MethodDeclaration> candidates = owner.getMethodsByName(call.getNameAsString()).stream()
                    .filter(method -> method.getParameters().size() == call.getArguments().size()).toList();
            if (candidates.size() == 1) {
                declaration = candidates.getFirst();
            }
        }
        if (declaration == null || declaration.getParameters().size() <= index) {
            return null;
        }
        Type parameter = declaration.getParameter(index).getType();
        return comparator(parameter) ? parameter : null;
    }

    private static Boolean resolvedArgument(MethodCallExpr call, int index) {
        ResolvedMethodDeclaration method = Types.bytecodeMethod(call).orElse(null);
        if (method == null) {
            return null;
        }
        try {
            if (index >= method.getNumberOfParams()) {
                return false;
            }
            ResolvedType argument = method.getParam(index).getType();
            return argument.isReferenceType()
                    && argument.asReferenceType().getQualifiedName().equals("java.util.Comparator");
        } catch (RuntimeException unresolved) {
            return null;
        }
    }

    private static boolean comparator(Type target) {
        if (!(target instanceof ClassOrInterfaceType named) || !"Comparator".equals(named.getNameAsString())) {
            return false;
        }
        if (named.getScope().isPresent()) {
            return named.getNameWithScope().equals("java.util.Comparator");
        }
        return ProjectDeclarations.of(target).find("Comparator", target).isEmpty()
                && target.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .noneMatch(item -> item.getNameAsString().endsWith(".Comparator")
                        && !item.getNameAsString().equals("java.util.Comparator"));
    }
}
