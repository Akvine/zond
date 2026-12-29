package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.model.typesystem.ReferenceTypeImpl;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import ru.akvine.zond.loaders.FileSystemSourceLoader;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Тип элемента стандартного коллектора может расшириться до типа из левой части присваивания. */
public final class CollectedResults {
    private static final String STREAM = "java.util.stream.Stream";
    private static final String COLLECTORS = "java.util.stream.Collectors";
    private static final Set<String> GENERAL = Set.of("java.util.Collection", "java.lang.Iterable");

    private CollectedResults() {
    }

    /** Проверяем оба конца цепочки, чтобы не принять пользовательский collect или toList за JDK. */
    public static Optional<ResolvedType> of(Expression expression) {
        if (!(expression instanceof MethodCallExpr call) || !call.getNameAsString().equals("collect")
                || call.getTypeArguments().isPresent() || call.getScope().isEmpty() || call.getArguments().size() != 1
                || !(Nodes.unwrap(call.getArgument(0)) instanceof MethodCallExpr collector)
                || !collector.getArguments().isEmpty()) {
            return Optional.empty();
        }
        String container = switch (collector.getNameAsString()) {
            case "toList", "toUnmodifiableList" -> "java.util.List";
            case "toSet", "toUnmodifiableSet" -> "java.util.Set";
            default -> null;
        };
        if (container == null) {
            return Optional.empty();
        }
        try {
            TypeSolver solver = call.findCompilationUnit()
                    .flatMap(unit -> unit.findData(FileSystemSourceLoader.TYPE_SOLVER)).orElse(null);
            if (solver == null || !jdkCollector(collector)) {
                return Optional.empty();
            }
            ResolvedReferenceType stream = Types.resolve(call.getScope().orElseThrow())
                    .filter(ResolvedType::isReferenceType).map(ResolvedType::asReferenceType).orElse(null);
            if (stream == null || !STREAM.equals(stream.getQualifiedName()) || stream.isRawType()) {
                return Optional.empty();
            }
            ResolvedType input = stream.typeParametersValues().getFirst();
            if (CallParameterTypes.concrete(input, 0) == null) {
                return Optional.empty();
            }
            ResolvedType element = elementType(call, collector, container, input);
            if (element == null || CallParameterTypes.concrete(element, 0) == null
                    || !element.isAssignableBy(input)) {
                return Optional.empty();
            }
            return Optional.of(new ReferenceTypeImpl(solver.solveType(container), List.of(element)));
        } catch (RuntimeException | StackOverflowError unavailable) {
            return Optional.empty();
        }
    }

    public static boolean jdkCollector(MethodCallExpr collector) {
        ResolvedMethodDeclaration selected = Types.bytecodeMethod(collector).orElse(null);
        return selected != null && selected.isStatic() && selected.getNumberOfParams() == 0
                && COLLECTORS.equals(selected.declaringType().getQualifiedName());
    }

    public static ResolvedType elementType(MethodCallExpr call, MethodCallExpr collector,
                                            String container, ResolvedType input) {
        if (collector.getTypeArguments().isPresent()) {
            List<Type> arguments = collector.getTypeArguments().orElseThrow();
            return arguments.size() == 1 ? Types.resolve(arguments.getFirst()).orElse(null) : null;
        }
        ResolvedType destination = destination(call).orElse(null);
        if (destination == null || !destination.isReferenceType()) {
            return input;
        }
        ResolvedReferenceType target = destination.asReferenceType();
        if (!container.equals(target.getQualifiedName()) && !GENERAL.contains(target.getQualifiedName())) {
            return input;
        }
        List<ResolvedType> arguments = target.typeParametersValues();
        if (arguments.size() != 1 || arguments.getFirst().isWildcard()) {
            return null;
        }
        return arguments.getFirst();
    }

    // До вывода аргумента JavaParser может не признать вызов numbers(List<Number>) применимым.
    // Единственное объявление без наследования даёт целевой тип без повторного решения того же вызова.
    public static Optional<ResolvedType> localParameter(MethodCallExpr consumer, int index) {
        if (consumer.getScope().filter(scope -> !scope.isThisExpr()
                || scope.asThisExpr().getTypeName().isPresent()).isPresent()) {
            return Optional.empty();
        }
        TypeDeclaration<?> owner = CallOverloads.owner(consumer);
        if (!(owner instanceof ClassOrInterfaceDeclaration type)
                || !type.getExtendedTypes().isEmpty() || !type.getImplementedTypes().isEmpty()) {
            return Optional.empty();
        }
        List<MethodDeclaration> candidates = DeclaredMembers.of(owner).methods(consumer.getNameAsString());
        if (candidates.size() != 1) {
            return Optional.empty();
        }
        MethodDeclaration method = candidates.getFirst();
        if (method.getParameters().size() != consumer.getArguments().size() || !method.getTypeParameters().isEmpty()
                || method.getParameter(index).isVarArgs()) {
            return Optional.empty();
        }
        return Types.resolve(method.getParameter(index).getType());
    }

    public static Optional<ResolvedType> destination(MethodCallExpr call) {
        Node value = call;
        while (value.getParentNode().orElse(null) instanceof EnclosedExpr parentheses) {
            value = parentheses;
        }
        Node parent = value.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator variable && !variable.getType().isVarType()) {
            return Types.resolve(variable.getType());
        }
        if (parent instanceof AssignExpr assignment && assignment.getValue() == value) {
            return Types.resolve(assignment.getTarget());
        }
        if (parent instanceof MethodCallExpr consumer && consumer.getScope().orElse(null) != value) {
            for (int i = 0; i < consumer.getArguments().size(); i++) {
                if (consumer.getArgument(i) == value) {
                    int index = i;
                    return GenericSignatures.of(consumer).map(GenericSignatures.Signature::parameters)
                            .filter(parameters -> index < parameters.size()).map(parameters -> parameters.get(index))
                            .or(() -> localParameter(consumer, index));
                }
            }
        }
        if (parent instanceof ReturnStmt) {
            for (Node node = parent; node != null; node = node.getParentNode().orElse(null)) {
                if (node instanceof LambdaExpr) {
                    break;
                }
                if (node instanceof MethodDeclaration method) {
                    return Types.resolve(method.getType());
                }
            }
        }
        return Optional.empty();
    }
}
