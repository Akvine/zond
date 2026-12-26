package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.Map;
import java.util.Optional;

/** Значения стандартных констант без загрузки и выполнения классов проверяемого проекта. */
public final class JdkConstants {
    private static final Map<String, Map<String, Object>> VALUES = Map.of(
            "Byte", Map.of("MIN_VALUE", (int) Byte.MIN_VALUE, "MAX_VALUE", (int) Byte.MAX_VALUE,
                    "SIZE", Byte.SIZE, "BYTES", Byte.BYTES),
            "Short", Map.of("MIN_VALUE", (int) Short.MIN_VALUE, "MAX_VALUE", (int) Short.MAX_VALUE,
                    "SIZE", Short.SIZE, "BYTES", Short.BYTES),
            "Integer", Map.of("MIN_VALUE", Integer.MIN_VALUE, "MAX_VALUE", Integer.MAX_VALUE,
                    "SIZE", Integer.SIZE, "BYTES", Integer.BYTES),
            "Long", Map.of("MIN_VALUE", Long.MIN_VALUE, "MAX_VALUE", Long.MAX_VALUE,
                    "SIZE", Long.SIZE, "BYTES", Long.BYTES),
            "Character", Map.of("MIN_VALUE", Character.MIN_VALUE, "MAX_VALUE", Character.MAX_VALUE,
                    "SIZE", Character.SIZE, "BYTES", Character.BYTES),
            "Float", Map.of("MIN_VALUE", Float.MIN_VALUE, "MAX_VALUE", Float.MAX_VALUE,
                    "MIN_NORMAL", Float.MIN_NORMAL, "SIZE", Float.SIZE, "BYTES", Float.BYTES,
                    "POSITIVE_INFINITY", Float.POSITIVE_INFINITY, "NEGATIVE_INFINITY", Float.NEGATIVE_INFINITY,
                    "NaN", Float.NaN, "MIN_EXPONENT", Float.MIN_EXPONENT, "MAX_EXPONENT", Float.MAX_EXPONENT),
            "Double", Map.of("MIN_VALUE", Double.MIN_VALUE, "MAX_VALUE", Double.MAX_VALUE,
                    "MIN_NORMAL", Double.MIN_NORMAL, "SIZE", Double.SIZE, "BYTES", Double.BYTES,
                    "POSITIVE_INFINITY", Double.POSITIVE_INFINITY, "NEGATIVE_INFINITY", Double.NEGATIVE_INFINITY,
                    "NaN", Double.NaN, "MIN_EXPONENT", Double.MIN_EXPONENT, "MAX_EXPONENT", Double.MAX_EXPONENT),
            "Math", Map.of("E", Math.E, "PI", Math.PI),
            "StrictMath", Map.of("E", StrictMath.E, "PI", StrictMath.PI));

    private JdkConstants() {
    }

    public static Optional<Object> read(FieldAccessExpr field) {
        Expression scope = Nodes.unwrap(field.getScope());
        if (scope instanceof NameExpr name) {
            String type = name.getNameAsString();
            Map<String, Object> constants = VALUES.get(type);
            if (constants == null || !constants.containsKey(field.getNameAsString())) {
                return Optional.empty();
            }
            if (LocalTypes.findDeclaration(name).isPresent()
                    || field.findCompilationUnit().isPresent() && !LibraryTypes.imported(field, "java.lang." + type, type)) {
                return Optional.empty();
            }
            return Optional.of(constants.get(field.getNameAsString()));
        }
        if (scope instanceof FieldAccessExpr owner && owner.getScope() instanceof FieldAccessExpr namespace
                && namespace.getNameAsString().equals("lang") && namespace.getScope() instanceof NameExpr root
                && root.getNameAsString().equals("java") && LocalTypes.findDeclaration(root).isEmpty()) {
            return Optional.ofNullable(VALUES.getOrDefault(owner.getNameAsString(), Map.of())
                    .get(field.getNameAsString()));
        }
        return Optional.empty();
    }
}
