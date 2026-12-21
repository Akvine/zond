package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Lombok;

import java.util.Set;

public final class MapperProperties {
    private static final Set<String> GENERATED = Set.of("GeneratedValue", "CreationTimestamp", "UpdateTimestamp",
            "CreatedDate", "LastModifiedDate", "JmixGeneratedValue");

    private MapperProperties() {
    }

    public static boolean generated(ClassOrInterfaceDeclaration owner, FieldDeclaration field, VariableDeclarator member,
                                    boolean builder) {
        if (Annotations.hasAny(field, GENERATED)) {
            return true;
        }
        if (builder || !Annotations.has(owner, "Entity")) {
            return false;
        }
        Expression value = member.getInitializer().orElse(null);
        return value instanceof ObjectCreationExpr creation && creation.getArguments().isEmpty()
                && LibraryTypes.isType(creation.getType(), "java.util.Date");
    }

    public static String setterProperty(ClassOrInterfaceDeclaration owner, MethodCallExpr call) {
        String suffix = call.getNameAsString().substring(3);
        String raw = "is" + suffix;
        if (!Character.isLowerCase(suffix.charAt(0)) && owner.getMethodsByName(call.getNameAsString()).isEmpty()
                && owner.getFieldByName(raw).filter(field -> Lombok.hasSetter(owner, field)
                        && field.getVariables().stream().anyMatch(variable -> variable.getNameAsString().equals(raw)
                                && variable.getType().asString().equals("boolean"))).isPresent()) {
            return raw;
        }
        return Character.toLowerCase(suffix.charAt(0)) + suffix.substring(1);
    }

    /** Сеттер получает связанный объект целиком. Его id не является id результата. */
    public static Parameter nestedValue(ClassOrInterfaceDeclaration owner, String property, MethodCallExpr setter) {
        if (setter.getArguments().size() == 1
                && LocalTypes.findDeclaration(setter.getArgument(0)).orElse(null) instanceof Parameter source
                && owner.getFieldByName(property).stream().flatMap(field -> field.getVariables().stream())
                        .anyMatch(member -> member.getNameAsString().equals(property)
                                && member.getType().asString().equals(source.getType().asString()))) {
            return source;
        }
        return null;
    }
}
