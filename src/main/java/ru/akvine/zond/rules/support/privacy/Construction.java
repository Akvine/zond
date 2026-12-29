package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LombokAccessors;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PropertyAccess;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Восстанавливает явные записи при создании объекта. Неизвестная стадия отменяет доказательство. */
public record Construction(TypeDeclaration<?> owner, ObjectCreationExpr constructor, Map<String, Expression> writes) {
    private static final int MAX_STEPS = 64;

    public boolean builder() {
        return constructor == null;
    }

    public static boolean candidate(MethodCallExpr call) {
        if (call.getScope().isEmpty() || call.getArguments().size() > 1) {
            return false;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        return scope.isObjectCreationExpr() || scope.isMethodCallExpr()
                || scope.isNameExpr() && call.getArguments().isEmpty() && call.getNameAsString().equals("build");
    }

    public static Optional<Construction> of(Expression input, LocalMutations mutations) {
        return of(input, mutations, 0);
    }

    public static Optional<Construction> of(Expression input, LocalMutations mutations, int depth) {
        if (depth > 4) {
            return Optional.empty();
        }
        if (input instanceof ObjectCreationExpr object) {
            return DiagnosticMethods.owner(object).map(owner -> new Construction(owner, object, Map.of()));
        }
        if (!(input instanceof MethodCallExpr last) || !candidate(last)) {
            return Optional.empty();
        }
        boolean builder = last.getArguments().isEmpty();
        Expression cursor = builder ? Nodes.unwrap(last.getScope().orElseThrow()) : last;
        List<MethodCallExpr> steps = new ArrayList<>();
        for (int i = 0; i < MAX_STEPS; i++) {
            if (cursor instanceof MethodCallExpr step && step.getArguments().size() == 1
                    && step.getScope().isPresent() && steps.size() < MAX_STEPS) {
                steps.add(step);
                cursor = Nodes.unwrap(step.getScope().get());
                continue;
            }
            if (builder && cursor.isNameExpr()) {
                Expression initial = LocalTypes.initialExpression(cursor);
                if (initial == cursor || !MutationChains.collect(cursor, last, mutations.before(cursor, cursor), steps)) {
                    return Optional.empty();
                }
                cursor = initial;
                continue;
            }
            break;
        }
        if (builder && cursor instanceof MethodCallExpr factory && factory.getArguments().isEmpty()) {
            if (factory.getNameAsString().equals("toBuilder")) {
                return copy(factory, steps, last, mutations, depth);
            }
            return builder(factory, steps, last);
        }
        if (!builder && cursor instanceof ObjectCreationExpr object) {
            return DiagnosticMethods.owner(object).flatMap(type -> setters(type, object, steps));
        }
        return Optional.empty();
    }

    public static Optional<Construction> setters(TypeDeclaration<?> type, ObjectCreationExpr object,
                                                  List<MethodCallExpr> steps) {
        LombokAccessors methods = LombokAccessors.of(type);
        Map<String, Expression> writes = new HashMap<>();
        for (MethodCallExpr step : steps) {
            String method = step.getNameAsString();
            String field = methods.writtenField(method).orElse(null);
            if (field == null || !methods.chainedSetter(method)
                    || !DeclaredMembers.of(type).methods(method).isEmpty()) {
                return Optional.empty();
            }
            // Идём от последнего вызова к первому. Ближайшая запись имеет приоритет.
            writes.putIfAbsent(field, step.getArgument(0));
        }
        return Optional.of(new Construction(type, object, Map.copyOf(writes)));
    }

    public static Optional<Construction> copy(MethodCallExpr factory, List<MethodCallExpr> steps, MethodCallExpr end,
                                              LocalMutations mutations, int depth) {
        Expression source = factory.getScope().map(Nodes::unwrap).orElse(null);
        if (source == null) {
            return Optional.empty();
        }
        Construction origin = of(LocalTypes.initialExpression(source), mutations, depth + 1).orElse(null);
        if (origin == null || !origin.builder()) {
            return Optional.empty();
        }
        List<LocalMutations.Write> writes = MutationChains.normalize(mutations.before(source, source), source,
                origin.owner());
        if (!writes.isEmpty()) {
            origin = origin.updated(source, writes).orElse(null);
            if (origin == null) {
                return Optional.empty();
            }
        }
        return builder(origin.owner(), factory, steps, end, origin);
    }

    /** toBuilder начинает с состояния объекта на момент копирования, включая последующие вызовы сеттеров. */
    public Optional<Construction> updated(Expression source, List<LocalMutations.Write> updates) {
        if (updates.size() > MAX_STEPS) {
            return Optional.empty();
        }
        Map<String, Expression> fields = new HashMap<>(writes);
        for (LocalMutations.Write change : updates) {
            String name = change.operation();
            if (change.site() instanceof MethodCallExpr call && call.getNameAsString().equals("toBuilder")
                    && call.getArguments().isEmpty() && MutationChains.receiver(call, source)) {
                continue;
            }
            if (change.conditional(source) || change.value() == null) {
                return Optional.empty();
            }
            String field;
            if (name.startsWith(".")) {
                field = name.substring(1);
            } else {
                field = LombokAccessors.of(owner).writtenField(name).orElse(null);
                if (field == null || !DeclaredMembers.of(owner).methods(name).isEmpty()) {
                    return Optional.empty();
                }
            }
            fields.put(field, change.value());
        }
        return Optional.of(new Construction(owner, null, Map.copyOf(fields)));
    }

    public static Optional<Construction> builder(MethodCallExpr factory, List<MethodCallExpr> steps, MethodCallExpr end) {
        Expression scope = factory.getScope().orElse(null);
        if (scope == null || !scope.isNameExpr() && !scope.isFieldAccessExpr()
                || LocalTypes.findDeclaration(scope).isPresent()) {
            return Optional.empty();
        }
        TypeDeclaration<?> owner = ProjectDeclarations.of(factory).find(scope.toString(), scope).orElse(null);
        return builder(owner, factory, steps, end, null);
    }

    public static Optional<Construction> builder(TypeDeclaration<?> owner, MethodCallExpr factory,
                                                 List<MethodCallExpr> steps, MethodCallExpr end, Construction origin) {
        if (!(owner instanceof ClassOrInterfaceDeclaration) || !owner.getConstructors().isEmpty()
                || !DeclaredMembers.of(owner).methods(factory.getNameAsString()).isEmpty()) {
            return Optional.empty();
        }
        AnnotationExpr annotation = Annotations.find(owner, "Builder")
                .filter(value -> AnnotationOrigin.matches(value, "lombok"))
                .or(() -> Annotations.find(owner, "SuperBuilder")
                        .filter(value -> AnnotationOrigin.matches(value, "lombok.experimental"))).orElse(null);
        if (annotation == null || !end.getNameAsString().equals(option(annotation, "buildMethodName", "build"))) {
            return Optional.empty();
        }
        if (origin == null && !factory.getNameAsString().equals(option(annotation, "builderMethodName", "builder"))) {
            return Optional.empty();
        }
        if (origin != null && AnnotationValues.expressions(annotation, Set.of("toBuilder")).stream()
                .map(ConstantValues::condition).flatMap(Optional::stream).noneMatch(Boolean.TRUE::equals)) {
            return Optional.empty();
        }
        String builderName = option(annotation, "builderClassName", owner.getNameAsString() + "Builder");
        if (owner.getMembers().stream().anyMatch(member -> member instanceof TypeDeclaration<?> nested
                && nested.getNameAsString().equals(builderName))) {
            return Optional.empty();
        }
        String prefix = option(annotation, "setterPrefix", "");
        Map<String, Expression> writes = new HashMap<>();
        for (MethodCallExpr step : steps) {
            String method = step.getNameAsString();
            if (!method.startsWith(prefix) || method.length() <= prefix.length()) {
                return Optional.empty();
            }
            String name = prefix.isEmpty() ? method : PropertyAccess.decapitalize(method.substring(prefix.length()));
            writes.putIfAbsent(name, step.getArgument(0));
        }
        if (origin != null) {
            origin.writes().forEach(writes::putIfAbsent);
        }
        return Optional.of(new Construction(owner, null, Map.copyOf(writes)));
    }

    public static String option(AnnotationExpr annotation, String name, String fallback) {
        return AnnotationValues.expressions(annotation, Set.of(name)).stream().map(ConstantValues::evaluate)
                .flatMap(Optional::stream).filter(String.class::isInstance).map(String.class::cast)
                .filter(text -> !text.isBlank()).findFirst().orElse(fallback);
    }

    public static boolean keepsInitializer(FieldDeclaration field) {
        return field.isFinal() || field.getAnnotations().stream().anyMatch(annotation ->
                annotation.getNameAsString().equals("Builder.Default")
                        || annotation.getNameAsString().equals("lombok.Builder.Default"));
    }
}
