package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.loaders.TypeImports;
import ru.akvine.zond.models.SourceFile;

import java.util.Set;

/** Связывает цепочку с конкретной библиотекой по типу источника, импорту или полному имени. */
public final class PublisherTypes {
    private static final String REACTOR = "reactor.core.publisher.";
    private static final String RX_JAVA = "io.reactivex.";
    private static final Set<String> PROJECT_REACTOR = Set.of("Mono", "Flux", "ParallelFlux");
    private static final Set<String> RX_TYPES = Set.of("Flowable", "Observable", "Single", "Maybe", "Completable");
    private static final Set<String> WEB_CLIENT = Set.of("bodyToMono", "bodyToFlux", "exchangeToMono", "exchangeToFlux");

    private PublisherTypes() {
    }

    public static boolean present(SourceFile source, boolean reactorOnly) {
        boolean imported = source.unit().getImports().stream()
                .map(item -> item.getNameAsString() + ".").anyMatch(name -> supported(name, reactorOnly));
        if (imported) {
            return true;
        }
        for (ClassOrInterfaceType type : source.nodesOf(ClassOrInterfaceType.class)) {
            if (type.getScope().isPresent() && supported(type.getNameWithScope(), reactorOnly)) {
                return true;
            }
        }
        return source.nodesOf(FieldAccessExpr.class).stream()
                .anyMatch(field -> publisherName(field.getNameAsString(), reactorOnly)
                        && supported(field.toString(), reactorOnly));
    }

    public static boolean reactor(Type type) {
        return publisher(type, true);
    }

    public static boolean knownNonPublisher(Expression reference) {
        return LibraryTypes.declared(reference).filter(type -> type.isClassOrInterfaceType() && !reactor(type))
                .isPresent();
    }

    public static boolean publisher(Expression value) {
        Expression current = value;
        for (int step = 0; step < 32; step++) {
            current = Nodes.unwrap(current);
            if (current instanceof MethodCallExpr call) {
                if (WEB_CLIENT.contains(call.getNameAsString())) {
                    return true;
                }
                if (call.getScope().isEmpty()) {
                    return false;
                }
                current = call.getScope().get();
                continue;
            }
            Type type = LibraryTypes.declared(current).orElse(null);
            if (type != null && !type.isVarType()) {
                return publisher(type, false);
            }
            if (type != null) {
                Expression initializer = ReactiveExecution.initializer(current);
                if (initializer != null) {
                    current = initializer;
                    continue;
                }
            }
            if (current instanceof FieldAccessExpr field) {
                return publisherName(field.getNameAsString(), false) && supported(field.toString(), false);
            }
            if (current.isNameExpr()) {
                String name = current.asNameExpr().getNameAsString();
                return publisherName(name, false) && validSource(current, name);
            }
            return false;
        }
        return false;
    }

    private static boolean publisher(Type type, boolean reactorOnly) {
        if (!(type instanceof ClassOrInterfaceType named) || !publisherName(named.getNameAsString(), reactorOnly)) {
            return false;
        }
        if (named.getScope().isPresent()) {
            return supported(named.getNameWithScope(), reactorOnly);
        }
        return validSource(named, named.getNameAsString());
    }

    private static boolean validSource(Node usage, String name) {
        if (ProjectDeclarations.of(usage).find(name, usage).isPresent()) {
            return false;
        }
        TypeImports imports = usage.findCompilationUnit().map(TypeImports::of).orElse(null);
        if (imports == null) {
            return false;
        }
        String prefix = PROJECT_REACTOR.contains(name) ? REACTOR : RX_JAVA;
        for (String imported : imports.explicit()) {
            if (imported.endsWith("." + name)) {
                return imported.startsWith(prefix);
            }
        }
        return !name.equals("Observable") || imports.wildcards().stream().anyMatch(path -> path.startsWith("io.reactivex"));
    }

    private static boolean publisherName(String name, boolean reactorOnly) {
        return PROJECT_REACTOR.contains(name) || !reactorOnly && RX_TYPES.contains(name);
    }

    private static boolean supported(String name, boolean reactorOnly) {
        return name.startsWith(REACTOR) || !reactorOnly && name.startsWith(RX_JAVA);
    }
}
