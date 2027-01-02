package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import ru.akvine.zond.loaders.FileSystemSourceLoader;

import java.util.Optional;
import java.util.Set;

/**
 * Для фабрик коллекций с литералами разных классов JavaParser иногда завышает нижнюю границу
 * wildcard до одного из входных типов. В контексте List&lt;Class&lt;?&gt;&gt; параметр E задан точно.
 */
public final class ClassLiteralCollections {
    private static final String LIST = "java.util.List";
    private static final String SET = "java.util.Set";
    private static final Set<String> SUPERTYPES = Set.of("java.util.Collection", "java.lang.Iterable");

    private ClassLiteralCollections() {
    }

    public static String factory(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (!(name.equals("of") || name.equals("asList")) || call.getTypeArguments().isPresent()
                || call.getArguments().isEmpty() || !call.getArgument(0).isClassExpr()
                || !call.getArguments().stream().allMatch(Expression::isClassExpr)) {
            return null;
        }
        if (name.equals("asList")) {
            return LibrarySymbols.qualified(call, "java.util.Arrays") ? LIST : null;
        }
        if (LibrarySymbols.qualified(call, LIST)) {
            return LIST;
        }
        return LibrarySymbols.qualified(call, SET) ? SET : null;
    }

    public static Optional<ResolvedType> target(MethodCallExpr call) {
        String factory = factory(call);
        if (factory == null) {
            return Optional.empty();
        }
        Type target = context(call, factory);
        if (target == null) {
            return Optional.empty();
        }
        ResolvedReferenceType resolved = compatible(target, factory);
        if (resolved == null) {
            return Optional.empty();
        }
        if (resolved.getQualifiedName().equals(factory)) {
            return Optional.of(resolved);
        }
        TypeSolver solver = call.findCompilationUnit()
                .flatMap(unit -> unit.findData(FileSystemSourceLoader.TYPE_SOLVER)).orElse(null);
        return solver == null ? Optional.empty()
                : MappedResults.container(factory, resolved.typeParametersValues().getFirst(), solver);
    }

    public static ResolvedReferenceType compatible(Type type, String factory) {
        if (!type.isClassOrInterfaceType() || type.asClassOrInterfaceType().getTypeArguments().isEmpty()) {
            return null;
        }
        ResolvedType target = Types.resolve(type).orElse(null);
        if (target == null || !target.isReferenceType()) {
            return null;
        }
        ResolvedReferenceType container = target.asReferenceType();
        if ((!container.getQualifiedName().equals(factory) && !SUPERTYPES.contains(container.getQualifiedName()))
                || container.typeParametersValues().size() != 1
                || !container.typeParametersValues().getFirst().describe().equals("java.lang.Class<?>")) {
            return null;
        }
        return container;
    }

    public static Type context(MethodCallExpr call, String factory) {
        Node node = call;
        while (node.getParentNode().orElse(null) instanceof EnclosedExpr parent) {
            node = parent;
        }
        Node parent = node.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator variable && variable.getInitializer().orElse(null) == node) {
            return variable.getType();
        }
        if (parent instanceof AssignExpr assignment && assignment.getValue() == node
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            return LibraryTypes.declared(assignment.getTarget()).orElse(null);
        }
        if (parent instanceof ReturnStmt && Nodes.enclosingCallable(parent).orElse(null) instanceof MethodDeclaration method
                && !Nodes.isInNestedScope(parent, method)) {
            return method.getType();
        }
        if (parent instanceof MethodCallExpr use && use.getArguments().size() == 1 && use.getArgument(0) == node) {
            MethodDeclaration method = receiverMethod(use, factory);
            return method == null ? null : method.getParameter(0).getType();
        }
        return null;
    }

    /** Перегрузка с массивом несовместима с коллекцией. Два подходящих метода требуют полного вывода JavaParser. */
    public static MethodDeclaration receiverMethod(MethodCallExpr use, String factory) {
        Expression receiver = use.getScope().orElse(null);
        if (factory == null || use.getTypeArguments().isPresent() || receiver == null
                || !(receiver.isObjectCreationExpr() && receiver.asObjectCreationExpr().getAnonymousClassBody().isEmpty()
                || receiver.isNameExpr() && LocalTypes.findDeclaration(receiver).isPresent())
                || !(ConcreteReceiver.owner(receiver).orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || owner.isInterface() || !owner.getExtendedTypes().isEmpty() || !owner.getImplementedTypes().isEmpty()) {
            return null;
        }
        MethodDeclaration candidate = null;
        for (MethodDeclaration method : DeclaredMembers.of(owner).methods(use.getNameAsString())) {
            if (method.getParameters().stream().anyMatch(parameter -> parameter.isVarArgs())) {
                return null;
            }
            if (method.getParameters().size() != 1 || method.getParameter(0).getType().isArrayType()) {
                continue;
            }
            if (candidate != null || !method.isPublic() || method.isStatic() || !method.getTypeParameters().isEmpty()
                    || compatible(method.getParameter(0).getType(), factory) == null) {
                return null;
            }
            candidate = method;
        }
        return candidate;
    }
}
