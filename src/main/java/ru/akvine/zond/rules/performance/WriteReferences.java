package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.performance.WriteCommands.Kind;
import ru.akvine.zond.rules.support.ElementTypes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;

import java.util.Set;

public final class WriteReferences {
    private static final Set<String> CANDIDATES = Set.of("persist", "merge", "remove", "update", "batchUpdate", "execute");
    private static final Set<String> ENTITY = Set.of("persist", "merge", "remove");

    private WriteReferences() {
    }

    public static boolean candidate(MethodReferenceExpr reference) {
        return CANDIDATES.contains(reference.getIdentifier());
    }

    public static Kind command(MethodReferenceExpr reference, MethodCallExpr operation) {
        String name = reference.getIdentifier();
        String symbol = MethodReferences.receiverName(reference);
        Type type = LocalTypes.findDeclaration(reference, symbol).flatMap(LibraryTypes::declarationType).orElse(null);
        if (type == null) {
            return null;
        }
        if (ENTITY.contains(name) || name.equals("update")) {
            if (LibraryTypes.compatible(type, "org.hibernate.Session")
                    || ENTITY.contains(name) && (LibraryTypes.compatible(type, "jakarta.persistence.EntityManager")
                    || LibraryTypes.compatible(type, "javax.persistence.EntityManager"))) {
                return Kind.MANAGED;
            }
        }
        if (!LibraryTypes.compatible(type, "org.springframework.jdbc.core.JdbcTemplate")
                && !LibraryTypes.compatible(type, "org.springframework.jdbc.core.JdbcOperations")) {
            return null;
        }
        if (name.equals("update")) {
            return Kind.TEMPLATE;
        }
        Expression source = ElementTypes.callbackSource(operation).map(LocalTypes::initialExpression).orElse(null);
        if (source instanceof MethodCallExpr list && list.getNameAsString().equals("toList")) {
            source = list.getScope().orElse(null);
        }
        if (source instanceof MethodCallExpr map && map.getNameAsString().equals("map") && map.getArguments().size() == 1
                && map.getArgument(0) instanceof LambdaExpr lambda
                && lambda.getExpressionBody().filter(WriteCommands::mutation).isPresent()
                || source instanceof MethodCallExpr values && Evidence.named(values, "of", "asList")
                && (LibrarySymbols.on(values, "java.util.List") || LibrarySymbols.on(values, "java.util.Arrays"))
                && !values.getArguments().isEmpty() && values.getArguments().stream().allMatch(WriteCommands::mutation)) {
            return name.equals("batchUpdate") ? Kind.BATCH : Kind.TEMPLATE;
        }
        return null;
    }
}
