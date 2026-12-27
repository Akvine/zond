package ru.akvine.zond.rules.support.cache;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.Review;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Отдельно различаем хранилища одного типа с разными квалификаторами и сущности одного EntityManager. */
public record CacheRepository(String type, String qualifier, String entity) {
    private static final Pattern QUERY = Pattern.compile("(find|load|read|select|fetch|get|query|lookup)([A-Z].*)?");
    private static final Pattern INSERT = Pattern.compile("(add|create|insert|register|import|upsert|save|provision)([A-Z].*)?");
    private static final Set<String> WRITE = Set.of("save", "saveAndFlush", "saveAll", "saveAllAndFlush",
            "insert", "persist", "merge", "upsert", "create", "update", "delete", "remove", "deleteById",
            "deleteAll", "deleteAllById", "updateById", "replace");
    private static final Set<String> QUALIFIERS = Set.of("Qualifier", "Resource", "Named", "PersistenceContext");

    public static boolean isRead(MethodCallExpr call) {
        return QUERY.matcher(call.getNameAsString()).matches()
                && (Repositories.isRepositoryCall(call)
                || Evidence.entityManager(call) && Evidence.named(call, "find", "getReference"));
    }

    /** Известная реализация простого геттера не выполняет запрос, даже если класс помечен @Repository. */
    public static boolean costly(Review scan, MethodCallExpr call) {
        return Evidence.target(scan, call).flatMap(MethodDeclaration::getBody).map(body -> {
            if (body.getStatements().size() != 1 || !(body.getStatement(0) instanceof ReturnStmt result)) {
                return true;
            }
            Expression value = result.getExpression().map(Nodes::unwrap).orElse(null);
            if (value instanceof MethodCallExpr lookup && Evidence.named(lookup, "get", "getOrDefault")
                    && Set.of("Map", "HashMap", "ConcurrentHashMap", "ConcurrentMap", "ArrayList", "List")
                    .contains(Evidence.receiverType(lookup))) {
                return false;
            }
            return value != null && !value.isNameExpr() && !value.isLiteralExpr()
                    && !(value.isFieldAccessExpr() && value.asFieldAccessExpr().getScope().isThisExpr());
        }).orElse(true);
    }

    public static boolean isWrite(MethodCallExpr call) {
        return WRITE.contains(call.getNameAsString())
                && (Repositories.isRepositoryCall(call) || Evidence.entityManager(call)
                && Evidence.named(call, "persist", "merge", "remove"));
    }

    public static boolean candidate(MethodDeclaration method) {
        return INSERT.matcher(method.getNameAsString()).matches()
                || method.findFirst(MethodCallExpr.class, call -> Evidence.named(call, "insert", "persist",
                        "create", "upsert")).isPresent();
    }

    public static boolean creates(MethodDeclaration method, MethodCallExpr call) {
        return Evidence.named(call, "insert", "persist", "create", "upsert")
                || INSERT.matcher(method.getNameAsString()).matches() && !Evidence.named(call, "delete", "remove",
                        "deleteById", "deleteAll", "deleteAllById", "update", "updateById");
    }

    public static Optional<CacheRepository> of(MethodCallExpr call, ProjectClasses classes) {
        Node root = call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null);
        if (!(root instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || !(variable.getType() instanceof ClassOrInterfaceType declared)) {
            return Optional.empty();
        }
        String type = classes.resolveType(declared).flatMap(TypeDeclaration::getFullyQualifiedName)
                .orElseGet(declared::asString);
        String qualifier = qualifier(field, variable, classes);
        if (qualifier == null) {
            return Optional.empty();
        }
        if (!Evidence.entityManager(call)) {
            return Optional.of(new CacheRepository(type, qualifier, ""));
        }
        if (call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        Expression item = Nodes.unwrap(call.getArgument(0));
        Optional<String> entity = item instanceof ClassExpr literal
                ? Optional.of(LocalTypes.typeName(literal.getType())) : LocalTypes.typeOf(item);
        return entity.map(name -> new CacheRepository(type, qualifier, name));
    }

    private static String qualifier(FieldDeclaration field, VariableDeclarator variable, ProjectClasses classes) {
        AnnotationExpr qualifier = Annotations.find(field, QUALIFIERS).orElse(null);
        if (qualifier != null) {
            List<Expression> values = AnnotationValues.expressions(qualifier, Set.of("name", "value", "unitName"));
            if (values.size() == 1) {
                return AnnotationValues.text(values.getFirst(), classes).orElse(null);
            }
            if (qualifier.getName().getIdentifier().equals("Resource")) {
                return variable.getNameAsString();
            }
            if (!qualifier.getName().getIdentifier().equals("PersistenceContext")) {
                return null;
            }
        }
        if (variable.getInitializer().filter(Expression::isObjectCreationExpr).isPresent()) {
            return variable.findAncestor(TypeDeclaration.class)
                    .map(type -> type.getNameAsString() + "." + variable.getNameAsString()).orElse(null);
        }
        return "";
    }
}
