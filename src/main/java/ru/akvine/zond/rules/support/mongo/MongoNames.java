package ru.akvine.zond.rules.support.mongo;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Различает одноимённые классы по импорту и по типам, написанным в исходнике. */
public final class MongoNames {
    private static final String SYNC = "com.mongodb.client.";
    private static final String REACTIVE = "com.mongodb.reactivestreams.client.";
    private static final String MODEL = SYNC + "model.";
    private static final Set<String> BUILDERS = Set.of("Filters", "Updates", "Projections", "Aggregates",
            "Sorts", "Indexes", "Accumulators");
    private static final Set<String> OPTIONS = Set.of("IndexOptions", "UpdateOptions", "FindOneAndUpdateOptions",
            "FindOneAndReplaceOptions", "FindOneAndDeleteOptions", "ReplaceOptions", "CountOptions");
    private final Map<String, String> imports = new HashMap<>();
    private final Set<String> wildcard = new HashSet<>();
    private final Set<String> hidden = new HashSet<>();
    private final Map<String, String> methods = new HashMap<>();
    private final Set<String> staticOwners = new HashSet<>();

    public MongoNames(SourceFile source) {
        for (ImportDeclaration entry : source.unit().getImports()) {
            String name = entry.getNameAsString();
            if (entry.isStatic()) {
                if (entry.isAsterisk()) {
                    staticOwners.add(name);
                } else {
                    methods.merge(entry.getName().getIdentifier(), name.substring(0, Math.max(0, name.lastIndexOf('.'))),
                            (left, right) -> left.equals(right) ? left : "");
                }
            } else if (entry.isAsterisk()) {
                wildcard.add(name + ".");
            } else {
                imports.put(entry.getName().getIdentifier(), name);
            }
        }
        for (TypeDeclaration<?> type : source.nodesOf(TypeDeclaration.class)) {
            hidden.add(type.getNameAsString());
        }
    }

    public boolean matches(String written, String qualified) {
        if (written.contains(".")) {
            return written.equals(qualified);
        }
        if (hidden.contains(written) || !qualified.endsWith("." + written)) {
            return false;
        }
        String exact = imports.get(written);
        return exact != null ? exact.equals(qualified)
                : wildcard.contains(qualified.substring(0, qualified.length() - written.length()));
    }

    public boolean driverType(Expression target, String type) {
        Expression value = Nodes.unwrap(target);
        String written = LocalTypes.findDeclaration(value).map(MongoNames::declaredType).orElse("");
        if (written.isEmpty()) {
            written = LocalTypes.typeOf(value).orElse("");
        }
        return matches(written, SYNC + type) || matches(written, REACTIVE + type);
    }

    private static String declaredType(Node declaration) {
        if (declaration instanceof Parameter parameter && parameter.getType().isClassOrInterfaceType()) {
            return parameter.getType().asClassOrInterfaceType().getNameWithScope();
        }
        if (declaration instanceof VariableDeclarator variable && variable.getType().isClassOrInterfaceType()) {
            return variable.getType().asClassOrInterfaceType().getNameWithScope();
        }
        return "";
    }

    public String created(ObjectCreationExpr creation) {
        String name = creation.getType().getNameAsString();
        String written = creation.getType().getNameWithScope();
        if (bson(written, name) || OPTIONS.contains(name) && matches(written, MODEL + name)) {
            return name;
        }
        return "";
    }

    private boolean bson(String written, String name) {
        return switch (name) {
            case "Document", "BsonDocument", "BsonString", "BsonInt32", "BsonInt64", "BsonDouble",
                    "BsonBoolean", "BsonArray", "BsonNull" -> matches(written, "org.bson." + name);
            default -> false;
        };
    }

    public String owner(MethodCallExpr call) {
        String written;
        if (call.getScope().isPresent()) {
            Expression scope = Nodes.unwrap(call.getScope().get());
            if (!scope.isNameExpr() && !scope.isFieldAccessExpr()
                    || LocalTypes.findDeclaration(scope).isPresent()) {
                return "";
            }
            written = Nodes.text(scope);
        } else {
            written = methods.getOrDefault(call.getNameAsString(), "");
            if (written.isEmpty() && staticOwners.size() == 1 && !methods.containsKey(call.getNameAsString())) {
                written = staticOwners.iterator().next();
            }
        }
        String name = written.substring(written.lastIndexOf('.') + 1);
        if (bson(written, name) || BUILDERS.contains(name) && matches(written, MODEL + name)
                || javaUtility(written, name)) {
            return name;
        }
        return "";
    }

    private boolean javaUtility(String written, String name) {
        return switch (name) {
            case "List", "Set", "Arrays", "Map", "Collections" -> matches(written, "java.util." + name);
            default -> false;
        };
    }
}
