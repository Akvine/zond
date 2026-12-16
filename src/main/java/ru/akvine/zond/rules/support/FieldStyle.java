package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.models.SourceFile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Модификаторы полей могут быть частью контракта ORM, сериализатора или генератора методов. */
@UtilityClass
public class FieldStyle {
    private static final Set<String> MANAGED = Set.of(
            "Entity", "Embeddable", "MappedSuperclass", "Document", "ConfigurationProperties", "JsonAutoDetect",
            "Data", "Value", "Setter", "Builder", "SuperBuilder", "NoArgsConstructor", "AllArgsConstructor",
            "RequiredArgsConstructor", "FieldDefaults", "XmlAccessorType", "Generated");

    public boolean eligible(ClassOrInterfaceDeclaration owner) {
        if (owner.isInterface() || TestClasses.isInside(owner)) {
            return false;
        }
        for (AnnotationExpr annotation : owner.getAnnotations()) {
            if (MANAGED.contains(annotation.getName().getIdentifier())) {
                return false;
            }
        }
        return true;
    }

    public boolean eligible(FieldDeclaration field) {
        return field.getAnnotations().isEmpty() && field.getVariables().size() == 1
                && !field.isVolatile() && field.getElementType().getAnnotations().isEmpty();
    }

    // Собираем только имена проверяемых полей. Конкретное объявление уточняется в месте использования.
    public Map<String, List<Expression>> references(SourceFile file, List<VariableDeclarator> fields) {
        Map<String, List<Expression>> references = new HashMap<>();
        if (fields.isEmpty()) {
            return references;
        }
        for (VariableDeclarator variable : fields) {
            references.computeIfAbsent(variable.getNameAsString(), ignored -> new ArrayList<>());
        }
        for (NameExpr name : file.nodesOf(NameExpr.class)) {
            List<Expression> matches = references.get(name.getNameAsString());
            if (matches != null) {
                matches.add(name);
            }
        }
        for (FieldAccessExpr access : file.nodesOf(FieldAccessExpr.class)) {
            List<Expression> matches = references.get(access.getNameAsString());
            if (matches != null) {
                matches.add(access);
            }
        }
        return references;
    }
}
