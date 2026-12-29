package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.logic.InferenceVariableType;
import com.github.javaparser.resolution.model.typesystem.ReferenceTypeImpl;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import ru.akvine.zond.loaders.FileSystemSourceLoader;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * JavaParser иногда оставляет Stream&lt;R&gt; вместо результата ссылки на метод.
 * У промежуточного map нет целевого типа присваивания. Берём результат конкретного метода,
 * а для последующих операций подставляем тип элемента в сигнатуру JDK.
 */
public final class MappedResults {
    private static final String STREAM = "java.util.stream.Stream";
    private static final String OPTIONAL = "java.util.Optional";
    private static final String FUTURE = "java.util.concurrent.CompletableFuture";
    private static final String STAGE = "java.util.concurrent.CompletionStage";
    private static final Set<String> MAPPINGS = Set.of("map", "flatMap", "thenApply", "thenApplyAsync",
            "thenCompose", "thenComposeAsync");
    private static final Set<String> PIPELINE = Set.of("filter", "peek", "sorted", "distinct", "limit",
            "skip", "dropWhile", "takeWhile", "parallel", "sequential", "unordered", "onClose", "findFirst",
            "findAny", "min", "max", "toList", "iterator", "spliterator", "or", "stream", "get", "orElse",
            "orElseThrow", "orElseGet", "join", "getNow", "toCompletableFuture");
    private static final int MAX_CHAIN = 32;
    private static final int MAX_DEPTH = 5;

    private MappedResults() {
    }

    /** Вызывается под блокировкой Types. При неполном classpath сохраняем исходный вывод решателя. */
    public static ResolvedType refine(MethodCallExpr call, ResolvedType inferred) {
        String name = call.getNameAsString();
        if (name.equals("collect")) {
            return CollectedResults.of(call).orElse(inferred);
        }
        try {
            if ((MAPPINGS.contains(name) || PIPELINE.contains(name))
                    && (mapsReference(call) || unknown(inferred, 0))) {
                return infer(call).orElse(inferred);
            }
        } catch (RuntimeException | StackOverflowError unavailable) {
            return inferred;
        }
        return inferred;
    }

    public static Optional<ResolvedType> recover(Expression value) {
        if (!(value instanceof MethodCallExpr call)) {
            return Optional.empty();
        }
        String name = call.getNameAsString();
        if (name.equals("collect")) {
            return CollectedResults.of(call);
        }
        if (!MAPPINGS.contains(name) && !PIPELINE.contains(name)) {
            return Optional.empty();
        }
        try {
            return infer(call);
        } catch (RuntimeException | StackOverflowError unavailable) {
            return Optional.empty();
        }
    }

    public static boolean unknown(ResolvedType value, int depth) {
        if (depth >= MAX_DEPTH) {
            return false;
        }
        if (value.isTypeVariable() || value.isInferenceVariable() || value instanceof InferenceVariableType) {
            return true;
        }
        if (value.isArray()) {
            return unknown(value.asArrayType().getComponentType(), depth + 1);
        }
        if (value.isReferenceType()) {
            for (ResolvedType parameter : value.asReferenceType().typeParametersValues()) {
                if (unknown(parameter, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static Optional<ResolvedType> infer(MethodCallExpr call) {
        if (call.getScope().isEmpty() || call.getTypeArguments().isPresent() || !bounded(call)) {
            return Optional.empty();
        }
        TypeSolver solver = call.findCompilationUnit()
                .flatMap(unit -> unit.findData(FileSystemSourceLoader.TYPE_SOLVER)).orElse(null);
        if (solver == null) {
            return Optional.empty();
        }
        ResolvedReferenceType receiver = Types.resolve(call.getScope().orElseThrow())
                .filter(ResolvedType::isReferenceType).map(ResolvedType::asReferenceType).orElse(null);
        if (receiver == null) {
            return Optional.empty();
        }
        String container = receiver.getQualifiedName();
        if (!STREAM.equals(container) && !OPTIONAL.equals(container) && !FUTURE.equals(container) && !STAGE.equals(container)) {
            return Optional.empty();
        }
        List<ResolvedType> inputs = receiver.typeParametersValues();
        if (inputs.size() != 1 || CallParameterTypes.concrete(inputs.getFirst(), 0) == null) {
            return Optional.empty();
        }
        ResolvedType input = inputs.getFirst();
        if (MAPPINGS.contains(call.getNameAsString())) {
            return mapped(call, container, input, solver);
        }
        return next(call, container, input, solver);
    }

    // При ковариантном переопределении иногда выводится конкретный, но более широкий
    // результат базового метода. Повторяем вывод только в цепочке с самой ссылкой.
    public static boolean mapsReference(MethodCallExpr call) {
        Expression current = call;
        for (int i = 0; i < MAX_CHAIN && current instanceof MethodCallExpr step; i++) {
            if (MAPPINGS.contains(step.getNameAsString())) {
                return !step.getArguments().isEmpty() && Nodes.unwrap(step.getArgument(0)).isMethodReferenceExpr();
            }
            if (!PIPELINE.contains(step.getNameAsString())) {
                return false;
            }
            current = step.getScope().orElse(null);
        }
        return false;
    }

    public static boolean bounded(MethodCallExpr call) {
        Expression current = call;
        for (int i = 0; i < MAX_CHAIN; i++) {
            if (!(current instanceof MethodCallExpr method)) {
                return true;
            }
            current = method.getScope().orElse(null);
        }
        return false;
    }

    public static Optional<ResolvedType> mapped(MethodCallExpr call, String container, ResolvedType input,
                                                TypeSolver solver) {
        String name = call.getNameAsString();
        boolean stage = STAGE.equals(container) || FUTURE.equals(container);
        if (stage != name.startsWith("then") || call.getArguments().isEmpty()
                || call.getArguments().size() > (name.endsWith("Async") ? 2 : 1)
                || !(Nodes.unwrap(call.getArgument(0)) instanceof MethodReferenceExpr reference)
                || !(call.getParentNode().orElse(null) instanceof MethodCallExpr parent)
                || parent.getScope().orElse(null) != call) {
            return Optional.empty();
        }
        ResolvedType output = ReferenceResults.of(reference, input, solver).orElse(null);
        if (output == null) {
            return Optional.empty();
        }
        if (name.equals("flatMap") || name.startsWith("thenCompose")) {
            String nested = stage ? STAGE : container;
            List<ResolvedType> elements = GenericSignatures.project(output, nested)
                    .map(ResolvedReferenceType::typeParametersValues).orElse(List.of());
            if (elements.size() != 1) {
                return Optional.empty();
            }
            output = elements.getFirst();
        }
        if (CallParameterTypes.concrete(output, 0) == null) {
            return Optional.empty();
        }
        return container(container, output, solver);
    }

    public static Optional<ResolvedType> next(MethodCallExpr call, String container, ResolvedType input,
                                              TypeSolver solver) {
        String name = call.getNameAsString();
        int arity = call.getArguments().size();
        if (OPTIONAL.equals(container)) {
            if (arity == 0 && (name.equals("get") || name.equals("orElseThrow"))
                    || arity == 1 && (name.equals("orElse") || name.equals("orElseGet") || name.equals("orElseThrow"))) {
                return Optional.of(input);
            }
            if (arity == 0 && name.equals("stream")) {
                return container(STREAM, input, solver);
            }
            if (arity == 1 && (name.equals("filter") || name.equals("or"))) {
                return container(OPTIONAL, input, solver);
            }
        }
        if (STREAM.equals(container)) {
            return stream(name, arity, input, solver);
        }
        if ((FUTURE.equals(container) || STAGE.equals(container)) && name.equals("toCompletableFuture") && arity == 0) {
            return container(FUTURE, input, solver);
        }
        if (FUTURE.equals(container) && (arity == 0 && (name.equals("get") || name.equals("join"))
                || arity == 2 && name.equals("get") || arity == 1 && name.equals("getNow"))) {
            return Optional.of(input);
        }
        return Optional.empty();
    }

    /** Даже если JavaParser прервал всю цепочку на map, последующие операции сохраняют тип элемента. */
    public static Optional<ResolvedType> stream(String name, int arity, ResolvedType input, TypeSolver solver) {
        if (arity == 0) {
            return switch (name) {
                case "toList" -> container("java.util.List", input, solver);
                case "iterator" -> container("java.util.Iterator", input, solver);
                case "spliterator" -> container("java.util.Spliterator", input, solver);
                case "findFirst", "findAny" -> container(OPTIONAL, input, solver);
                case "parallel", "sequential", "unordered", "sorted", "distinct" -> container(STREAM, input, solver);
                default -> Optional.empty();
            };
        }
        if (arity == 1) {
            return switch (name) {
                case "min", "max" -> container(OPTIONAL, input, solver);
                case "filter", "peek", "sorted", "limit", "skip", "dropWhile", "takeWhile", "onClose" ->
                        container(STREAM, input, solver);
                default -> Optional.empty();
            };
        }
        return Optional.empty();
    }

    public static Optional<ResolvedType> container(String name, ResolvedType element, TypeSolver solver) {
        return Optional.of(new ReferenceTypeImpl(solver.solveType(name), List.of(element)));
    }
}
