package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.loaders.LibraryApi;
import ru.akvine.zond.rules.flow.BytecodeContracts;

import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

public final class LibraryAnnotations {
    private LibraryAnnotations() {
    }

    public static Optional<LibraryApi.Annotation> contract(AnnotationExpr usage) {
        return usage.findCompilationUnit().flatMap(unit -> unit.findData(BytecodeContracts.KEY))
                .flatMap(contracts -> contracts.api().resolve(usage));
    }

    public static long defaultNumber(AnnotationExpr usage, String name, long fallback) {
        return contract(usage).map(api -> api.integerDefaults().getOrDefault(name, fallback)).orElse(fallback);
    }

    public static Set<String> arguments(AnnotationExpr usage) {
        if (usage.isSingleMemberAnnotationExpr()) {
            return Set.of("value");
        }
        if (usage.isMarkerAnnotationExpr()) {
            return Set.of();
        }
        Set<String> arguments = new TreeSet<>();
        usage.asNormalAnnotationExpr().getPairs().forEach(pair -> arguments.add(pair.getNameAsString()));
        return arguments;
    }
}
