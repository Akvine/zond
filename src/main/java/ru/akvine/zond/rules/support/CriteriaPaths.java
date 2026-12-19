package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Пути Criteria API от типизированного Root/Join, включая сгенерированные атрибуты JPA. */
public final class CriteriaPaths {
    private static final Set<String> TRAVERSALS = Set.of("get", "join", "fetch");
    private static final Set<String> PATHS = Set.of("Root", "Join", "Path", "ListJoin", "SetJoin", "MapJoin", "CollectionJoin");

    private CriteriaPaths() {
    }

    public static Optional<String> missing(MethodCallExpr use, ProjectClasses classes) {
        if (!TRAVERSALS.contains(use.getNameAsString()) || use.getScope().isEmpty()) {
            return Optional.empty();
        }
        List<Expression> pathFromLeaf = new ArrayList<>();
        Expression base = use;
        for (int step = 0; step < 24; step++) {
            if (base instanceof MethodCallExpr call && TRAVERSALS.contains(call.getNameAsString())
                    && call.getScope().isPresent() && !call.getArguments().isEmpty()) {
                pathFromLeaf.add(call.getArgument(0));
                base = Nodes.unwrap(call.getScope().get());
                continue;
            }
            // Строковый join допускает произвольные аргументы типа. Реальную сущность задаёт связь.
            if (base.isNameExpr() && LocalTypes.findDeclaration(base).orElse(null) instanceof VariableDeclarator local
                    && local.getInitializer().isPresent() && local.getType() instanceof ClassOrInterfaceType declared
                    && PATHS.contains(declared.getNameAsString()) && !declared.getNameAsString().equals("Root")) {
                if (ConstantValues.isReassigned(local)) {
                    return Optional.empty();
                }
                base = Nodes.unwrap(local.getInitializer().orElseThrow());
                continue;
            }
            break;
        }
        if (pathFromLeaf.isEmpty()) {
            return Optional.empty();
        }
        ClassOrInterfaceDeclaration current = root(base, classes).orElse(null);
        // Аргументы собраны от последнего get к Root. Проверяем типы в обратном порядке.
        for (int i = pathFromLeaf.size() - 1; i >= 0; i--) {
            if (current == null) {
                break;
            }
            String name = attribute(pathFromLeaf.get(i), current);
            if (name.isBlank()) {
                break;
            }
            if (i == 0) {
                return JpaProperties.findMissing(current, List.of(name), classes);
            }
            current = JpaProperties.typeOf(current, List.of(name), classes).orElse(null);
        }
        return Optional.empty();
    }

    public static Optional<ClassOrInterfaceDeclaration> root(Expression base, ProjectClasses classes) {
        Node source = LocalTypes.findDeclaration(base).orElse(null);
        if (source instanceof Parameter parameter && parameter.getParentNode().orElse(null) instanceof LambdaExpr lambda
                && lambda.getParameters().size() == 3 && lambda.getParameter(0) == parameter) {
            Optional<ClassOrInterfaceDeclaration> entity = specification(lambda, classes);
            if (entity.isPresent()) {
                return entity;
            }
        }
        Type declared = Optional.ofNullable(source).map(node -> switch (node) {
            case VariableDeclarator variable -> variable.getType();
            case Parameter parameter -> parameter.getType();
            default -> null;
        }).orElse(null);
        if (!(declared instanceof ClassOrInterfaceType type) || !PATHS.contains(type.getNameAsString())
                || type.getTypeArguments().isEmpty()) {
            return Optional.empty();
        }
        String api = type.getNameWithScope();
        if (!api.startsWith("jakarta.persistence.criteria.") && !api.startsWith("javax.persistence.criteria.")) {
            boolean imported = base.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                    .filter(entry -> !entry.isStatic())
                    .anyMatch(entry -> Set.of("jakarta.persistence.criteria", "javax.persistence.criteria")
                            .contains(entry.isAsterisk() ? entry.getNameAsString()
                                    : entry.getName().getQualifier().map(Object::toString).orElse(""))
                            && (entry.isAsterisk() || entry.getName().getIdentifier().equals(api)));
            if (!imported || classes.resolve(type).isPresent()) {
                return Optional.empty();
            }
        }
        return type.getTypeArguments().orElseThrow().getLast().filter(Type::isClassOrInterfaceType)
                .flatMap(argument -> classes.resolve(argument.asClassOrInterfaceType()))
                .filter(entity -> Annotations.hasAny(entity, Set.of("Entity", "Embeddable", "MappedSuperclass")));
    }

    public static Optional<ClassOrInterfaceDeclaration> specification(LambdaExpr lambda, ProjectClasses classes) {
        Node context = lambda.getParentNode().orElse(null);
        Type result;
        if (context instanceof ReturnStmt statement) {
            if (statement.findAncestor(LambdaExpr.class).isPresent()) {
                return Optional.empty();
            }
            result = statement.findAncestor(MethodDeclaration.class).map(MethodDeclaration::getType).orElse(null);
        } else if (context instanceof VariableDeclarator variable) {
            result = variable.getType();
        } else {
            return Optional.empty();
        }
        if (!(result instanceof ClassOrInterfaceType type) || !type.getNameAsString().equals("Specification")
                || type.getTypeArguments().isEmpty() || classes.resolve(type).isPresent()) {
            return Optional.empty();
        }
        String api = "org.springframework.data.jpa.domain.Specification";
        if (!api.equals(type.getNameWithScope()) && lambda.findCompilationUnit().stream()
                .flatMap(unit -> unit.getImports().stream()).noneMatch(entry -> !entry.isStatic()
                        && (api.equals(entry.getNameAsString()) || entry.isAsterisk()
                        && entry.getNameAsString().equals("org.springframework.data.jpa.domain")))) {
            return Optional.empty();
        }
        return type.getTypeArguments().orElseThrow().getFirst().filter(Type::isClassOrInterfaceType)
                .flatMap(argument -> classes.resolve(argument.asClassOrInterfaceType()))
                .filter(entity -> Annotations.has(entity, "Entity"));
    }

    public static String attribute(Expression argument, ClassOrInterfaceDeclaration owner) {
        if (argument instanceof FieldAccessExpr field
                && field.getScope().toString().equals(owner.getNameAsString() + "_")) {
            String name = field.getNameAsString();
            if (Character.isLowerCase(name.charAt(0))) {
                return name;
            }
        }
        return QueryTexts.constant(argument).orElse("");
    }
}
