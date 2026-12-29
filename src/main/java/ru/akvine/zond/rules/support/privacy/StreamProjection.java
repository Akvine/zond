package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Lombok;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.Evaluation;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.Frame;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.RenderFormat;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.UNKNOWN;

/** Вывод элементов стандартного Stream после последнего map, включая перегруженные ссылки на методы. */
public record StreamProjection(MethodCallExpr operation, Expression mapper) {
    private static final int MAX_STEPS = 16;
    private static final Set<String> PRESERVING = Set.of("filter", "sorted", "distinct", "parallel", "sequential",
            "unordered", "limit", "skip", "takeWhile", "dropWhile");
    private static final Set<String> COLLECTORS = Set.of("toList", "toSet", "toUnmodifiableList", "toUnmodifiableSet");
    private static final Set<String> STREAM = Set.of("java.util.stream.Stream");

    public static boolean terminal(MethodCallExpr method) {
        if (method.getNameAsString().equals("toList")) {
            return method.getArguments().isEmpty();
        }
        return method.getNameAsString().equals("collect") && method.getArguments().size() == 1
                && Nodes.unwrap(method.getArgument(0)) instanceof MethodCallExpr collector
                && collector.getArguments().isEmpty() && COLLECTORS.contains(collector.getNameAsString())
                && LibrarySymbols.on(collector, "java.util.stream.Collectors");
    }

    public static Optional<StreamProjection> of(MethodCallExpr method) {
        if (!terminal(method) || method.getScope().isEmpty()) {
            return Optional.empty();
        }
        Expression current = Nodes.unwrap(method.getScope().get());
        MethodCallExpr mapped = null;
        for (int step = 0; step < MAX_STEPS && current instanceof MethodCallExpr call; step++) {
            String name = call.getNameAsString();
            if (name.equals("map") && call.getArguments().size() == 1) {
                if (mapped == null) {
                    mapped = call;
                }
            } else if (!PRESERVING.contains(name)) {
                break;
            }
            if (call.getScope().isEmpty()) {
                return Optional.empty();
            }
            current = Nodes.unwrap(call.getScope().get());
        }
        if (mapped == null || !jdkStream(current)) {
            return Optional.empty();
        }
        return Optional.of(new StreamProjection(mapped, Nodes.unwrap(mapped.getArgument(0))));
    }

    public static boolean jdkStream(Expression source) {
        Optional<Boolean> resolved = Types.isKindOf(source, STREAM);
        if (resolved.isPresent()) {
            return resolved.get();
        }
        if (!(source instanceof MethodCallExpr call)) {
            return false;
        }
        if (call.getNameAsString().equals("of") && LibrarySymbols.on(call, "java.util.stream.Stream")) {
            return true;
        }
        if (call.getScope().isEmpty() || !call.getArguments().isEmpty()
                || !call.getNameAsString().equals("stream") && !call.getNameAsString().equals("parallelStream")) {
            return false;
        }
        Expression origin = Nodes.unwrap(call.getScope().get());
        if (ContainerValues.kind(origin) == ContainerValues.Kind.SEQUENCE
                || RenderShapes.of(origin).kind() == RenderShape.Kind.ELEMENTS) {
            return true;
        }
        return origin instanceof MethodCallExpr getter && Lombok.getterFieldType(getter)
                .map(type -> RenderShapes.of(type, Map.of()).kind() == RenderShape.Kind.ELEMENTS).orElse(false);
    }

    public static Optional<MethodDeclaration> target(MethodReferenceExpr reference) {
        TypeDeclaration<?> declaration = reference.getScope().isThisExpr()
                ? DiagnosticMethods.enclosing(reference).orElse(null)
                : MethodReferences.scopeType(reference)
                        .flatMap(name -> ProjectDeclarations.of(reference).find(name, reference)).orElse(null);
        if (!(declaration instanceof ClassOrInterfaceDeclaration owner)) {
            return Optional.empty();
        }
        List<MethodDeclaration> methods = MethodReferences.declarations(reference, owner);
        if (methods.size() != 1 || methods.getFirst().getBody().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(methods.getFirst());
    }

    public PrivateValue evaluate(Evaluation evaluation, Frame frame, int depth, RenderFormat format) {
        if (mapper instanceof LambdaExpr lambda) {
            if (lambda.getExpressionBody().isPresent()) {
                return evaluation.evaluate(lambda.getExpressionBody().get(), frame, depth, format);
            }
            return evaluation.alternatives(DiagnosticMethods.returns(lambda), frame, depth, format);
        }
        if (mapper instanceof MethodReferenceExpr reference) {
            MethodDeclaration method = target(reference).orElse(null);
            if (method != null) {
                Frame element = new Frame(frame.calls + 1);
                return evaluation.alternatives(DiagnosticMethods.returns(method), element, depth, format);
            }
        }
        return UNKNOWN;
    }
}
