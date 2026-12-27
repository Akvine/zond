package ru.akvine.zond.rules.support.mongo;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.QueryTexts;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Имена полей в проекции Spring Data зависят от модели репозитория. */
public final class MongoMapping {
    private static final Set<String> REPOSITORIES = Set.of("MongoRepository", "ReactiveMongoRepository",
            "CrudRepository", "ListCrudRepository", "Repository", "ReactiveCrudRepository");
    private static final Set<String> ID = Set.of("Id", "MongoId");
    private static final Set<String> FIELD_NAME = Set.of("name", "value");
    private final Map<String, String> fields = new HashMap<>();

    private MongoMapping() {
    }

    public static MongoMapping repository(AnnotationExpr annotation) {
        MongoMapping mapping = new MongoMapping();
        ClassOrInterfaceDeclaration owner = annotation.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner != null) {
            for (ClassOrInterfaceType parent : owner.getExtendedTypes()) {
                if (!REPOSITORIES.contains(parent.getNameAsString()) || parent.getTypeArguments().isEmpty()
                        || parent.getTypeArguments().get().isEmpty()) {
                    continue;
                }
                Type entity = parent.getTypeArguments().get().get(0);
                if (entity.isClassOrInterfaceType()) {
                    return model(entity.asClassOrInterfaceType());
                }
            }
        }
        mapping.fields.put("id", "_id");
        return mapping;
    }

    public static MongoMapping model(ClassOrInterfaceType type) {
        MongoMapping mapping = new MongoMapping();
        mapping.fields.put("id", "_id");
        ProjectDeclarations.of(type).find(type.getNameWithScope(), type).ifPresent(mapping::properties);
        return mapping;
    }

    private void properties(TypeDeclaration<?> type) {
        boolean explicit = type.getFields().stream().anyMatch(field -> Annotations.hasAny(field, ID));
        if (explicit) {
            fields.remove("id");
        }
        for (FieldDeclaration field : type.getFields()) {
            if (field.isStatic() || field.getVariables().size() != 1) {
                continue;
            }
            String name = field.getVariable(0).getNameAsString();
            if (Annotations.hasAny(field, ID)) {
                fields.put(name, "_id");
            } else {
                Annotations.find(field, "Field")
                        .flatMap(annotation -> AnnotationValues.expressions(annotation, FIELD_NAME).stream().findFirst())
                        .flatMap(QueryTexts::constant).filter(value -> !value.isBlank())
                        .ifPresent(value -> fields.put(name, value));
            }
        }
        if (type instanceof RecordDeclaration record) {
            for (Parameter parameter : record.getParameters()) {
                if (Annotations.hasAny(parameter, ID)) {
                    fields.remove("id");
                    fields.put(parameter.getNameAsString(), "_id");
                }
            }
        }
    }

    public YamlNode document(YamlNode source) {
        if (!source.isMap() || fields.isEmpty()) {
            return source;
        }
        Map<String, YamlNode> values = new LinkedHashMap<>();
        for (Map.Entry<String, YamlNode> field : source.entries().entrySet()) {
            String name = field.getKey();
            int dot = name.indexOf('.');
            String root = dot < 0 ? name : name.substring(0, dot);
            String mapped = fields.getOrDefault(root, root) + (dot < 0 ? "" : name.substring(dot));
            if (values.put(mapped, field.getValue()) != null) {
                return YamlNode.missing();
            }
        }
        return YamlNode.map(source.line(), values);
    }
}
