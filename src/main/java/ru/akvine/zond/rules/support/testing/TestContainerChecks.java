package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.Set;

/** Расширение проверяет тип поля и запускает контейнер после инициализации полей той же области. */
public final class TestContainerChecks {
    public enum Kind { TYPE, PORT }

    private static final String JUNIT = "org.testcontainers.junit.jupiter";
    private static final String CONTAINERS = "org.testcontainers.containers.";
    private static final Set<String> INVALID = Set.of(
            "java.lang.String", "java.lang.Object", "java.lang.Integer", "java.lang.Long", "java.lang.Boolean",
            "java.util.List", "java.util.Optional", "java.util.Set", "java.util.Map", "java.util.Collection",
            "java.util.function.Supplier", "java.lang.AutoCloseable", "java.lang.Runnable",
            CONTAINERS + "Container", CONTAINERS + "ContainerState");
    private static final Set<String> KNOWN = Set.of("GenericContainer", "PostgreSQLContainer", "MySQLContainer",
            "MariaDBContainer", "MongoDBContainer", "KafkaContainer", "RabbitMQContainer", "CassandraContainer",
            "MSSQLServerContainer", "OracleContainer", "ElasticsearchContainer", "LocalStackContainer");

    private TestContainerChecks() {
    }

    public static void inspect(Review scan, Kind kind) {
        if (kind == Kind.PORT) {
            scan.calls("getMappedPort", "getFirstMappedPort").forEach(call -> checkPort(scan, call));
            return;
        }
        for (ClassOrInterfaceDeclaration owner : scan.classes().all()) {
            if (managed(owner)) {
                for (FieldDeclaration field : owner.getFields()) {
                    if (container(field)) {
                        field.getVariables().stream().filter(variable -> invalidType(scan, variable.getType()))
                                .forEach(variable -> scan.reportAt(variable, "Расширение проверяет тип самого поля. "
                                        + "Укажите тип, реализующий org.testcontainers.lifecycle.Startable."));
                    }
                }
            }
        }
    }

    private static boolean managed(ClassOrInterfaceDeclaration owner) {
        return Annotations.findEffective(owner, Set.of("Testcontainers"))
                .filter(annotation -> AnnotationOrigin.matches(annotation, JUNIT)).isPresent();
    }

    private static boolean container(FieldDeclaration field) {
        return Annotations.findEffective(field, Set.of("Container"))
                .filter(annotation -> AnnotationOrigin.matches(annotation, JUNIT)).isPresent();
    }

    private static boolean invalidType(Review scan, Type type) {
        if (type.isArrayType() || type.isPrimitiveType()) {
            return true;
        }
        if (!type.isClassOrInterfaceType()) {
            return false;
        }
        ClassOrInterfaceType named = type.asClassOrInterfaceType();
        if (INVALID.stream().anyMatch(api -> api.endsWith("." + named.getNameAsString())
                && LibraryTypes.isType(named, api))) {
            return true;
        }
        return scan.classes().resolve(named).filter(local -> local.getExtendedTypes().isEmpty()
                && local.getImplementedTypes().isEmpty()).isPresent();
    }

    private static void checkPort(Review scan, MethodCallExpr call) {
        FieldDeclaration use = call.findAncestor(FieldDeclaration.class).orElse(null);
        if (use == null || Nodes.isInNestedScope(call, use) || ConstantValues.isUnreachable(call, use)) {
            return;
        }
        Node receiver = call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null);
        if (!(receiver instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof FieldDeclaration source)
                || source.isStatic() != use.isStatic() || !container(source)
                || !(source.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || owner != use.getParentNode().orElse(null) || !managed(owner)
                || !createdHere(variable) || startedEarlier(owner, variable, use)) {
            return;
        }
        scan.reportAt(call, "Инициализация поля выполняется до запуска @Container. "
                + "Прочитайте порт после запуска или передайте поставщик значения.");
    }

    private static boolean createdHere(VariableDeclarator variable) {
        Expression value = variable.getInitializer().map(Nodes::unwrap).orElse(null);
        while (value instanceof MethodCallExpr call && call.getNameAsString().startsWith("with")) {
            value = call.getScope().map(Nodes::unwrap).orElse(null);
        }
        if (!(value instanceof ObjectCreationExpr creation) || creation.getAnonymousClassBody().isPresent()) {
            return false;
        }
        ClassOrInterfaceType type = creation.getType();
        String name = type.getNameAsString();
        if (!KNOWN.contains(name)) {
            return false;
        }
        if (type.getScope().isPresent()) {
            return type.getNameWithScope().startsWith("org.testcontainers.");
        }
        return LibraryTypes.isType(type, CONTAINERS + name)
                || type.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> !item.isAsterisk() && item.getNameAsString().startsWith("org.testcontainers.")
                        && item.getName().getIdentifier().equals(name));
    }

    private static boolean startedEarlier(ClassOrInterfaceDeclaration owner, VariableDeclarator variable,
                                          FieldDeclaration use) {
        for (BodyDeclaration<?> member : owner.getMembers()) {
            if (member == use) {
                break;
            }
            if (!member.isInitializerDeclaration() && !member.isFieldDeclaration()) {
                continue;
            }
            for (MethodCallExpr call : member.findAll(MethodCallExpr.class)) {
                if (Nodes.isInNestedScope(call, member)) {
                    continue;
                }
                if (call.getNameAsString().equals("start")
                        && call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == variable) {
                    return true;
                }
                if (call.getArguments().stream().anyMatch(arg -> LocalTypes.aliasRoot(arg).orElse(null) == variable)) {
                    return true;
                }
            }
        }
        return false;
    }
}
