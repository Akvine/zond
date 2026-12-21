package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.PropertyAccess;
import ru.akvine.zond.rules.support.SpringBeans;
import ru.akvine.zond.rules.support.Types;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Фабрика Spring строит единственную карту из всех реализаций интерфейса и передаёт её в фасад. */
public record RegistryFactory(EnumDeclaration keys, ClassOrInterfaceDeclaration contract, String selector,
                              ObjectCreationExpr construction) {
    private static final Set<String> SELECTION = Set.of("Primary", "Profile", "Qualifier", "Order", "Conditional",
            "Resource", "Value", "TestConfiguration");

    public static boolean unconditional(NodeWithAnnotations<?> bean) {
        return !Annotations.hasAny(bean, SELECTION)
                && Annotations.names(bean).stream().noneMatch(name -> name.startsWith("Conditional"));
    }

    public static Optional<RegistryFactory> find(ProjectClasses classes, ClassOrInterfaceDeclaration facade,
                                                  MethodCallExpr getter) {
        String property = PropertyAccess.readProperty(getter).orElse(null);
        if (property == null || facade.getFields().size() != 1 || SpringBeans.isBean(facade)
                || !facade.getConstructors().isEmpty() || !Annotations.hasAny(facade, Set.of("AllArgsConstructor", "RequiredArgsConstructor"))
                || !DirectProperties.directGetter(facade, property, getter.getNameAsString())) {
            return Optional.empty();
        }
        FieldDeclaration field = facade.getFields().getFirst();
        if (field.getVariables().size() != 1 || !field.isFinal() || !field.isPrivate() || field.isStatic()) {
            return Optional.empty();
        }
        VariableDeclarator map = field.getVariable(0);
        if (!map.getNameAsString().equals(property) || map.getInitializer().isPresent()
                || !LibraryTypes.isType(map.getType(), "java.util.Map")
                || facade.getMethods().stream().anyMatch(method -> !method.getNameAsString().equals(getter.getNameAsString()))) {
            return Optional.empty();
        }
        Node key = argument(map.getType(), 0);
        Node value = argument(map.getType(), 1);
        if (!(key instanceof EnumDeclaration enumeration) || !(value instanceof ClassOrInterfaceDeclaration contract)) {
            return Optional.empty();
        }
        List<MethodDeclaration> factories = classes.all().stream()
                .filter(type -> !ExecutionSources.test(classes.fileOf(type)))
                .flatMap(type -> type.getMethods().stream())
                .filter(method -> LocalTypes.typeName(method.getType()).equals(facade.getNameAsString())
                        && Annotations.has(method, "Bean")).limit(2).toList();
        if (factories.size() != 1) {
            return Optional.empty();
        }
        MethodDeclaration factory = factories.getFirst();
        if (!(factory.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !SpringBeans.isBean(owner) || !unconditional(owner) || !unconditional(factory)
                || factory.getBody().isEmpty() || factory.getParameters().size() != 1
                || factory.getType().toClassOrInterfaceType().flatMap(classes::resolve).orElse(null) != facade) {
            return Optional.empty();
        }
        Parameter beans = factory.getParameter(0);
        if (!unconditional(beans) || !LibraryTypes.isType(beans.getType(), "java.util.List")
                || argument(beans.getType(), 0) != contract) {
            return Optional.empty();
        }
        List<Statement> statements = factory.getBody().get().getStatements();
        if (statements.isEmpty() || statements.size() > 2 || !(statements.getLast() instanceof ReturnStmt result)
                || !(result.getExpression().orElse(null) instanceof ObjectCreationExpr creation)
                || creation.getArguments().size() != 1 || creation.getAnonymousClassBody().isPresent()
                || classes.resolve(creation.getType()).orElse(null) != facade) {
            return Optional.empty();
        }
        Expression source = creation.getArgument(0);
        if (statements.size() == 2) {
            VariableDeclarator local = LocalTypes.stableLocal(source).orElse(null);
            if (local == null || !Nodes.isInside(local, statements.getFirst())) {
                return Optional.empty();
            }
            source = local.getInitializer().orElse(null);
        }
        return selector(source, beans, contract).map(method -> new RegistryFactory(enumeration, contract, method, creation));
    }

    private static Node argument(Type type, int index) {
        return LibraryTypes.argument(type, index)
                .flatMap(arg -> ProjectDeclarations.of(type).find(arg.asString(), type)).orElse(null);
    }

    private static Optional<String> selector(Expression source, Parameter beans, ClassOrInterfaceDeclaration contract) {
        if (!(source instanceof MethodCallExpr collect) || !collect.getNameAsString().equals("collect")
                || collect.getArguments().size() != 1 || !(collect.getScope().orElse(null) instanceof MethodCallExpr stream)
                || !stream.getNameAsString().equals("stream") || !stream.getArguments().isEmpty()
                || stream.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) != beans
                || !(collect.getArgument(0) instanceof MethodCallExpr collector) || collector.getArguments().size() != 2
                || !staticCall(collector, "java.util.stream.Collectors", "toMap")
                || !(collector.getArgument(0) instanceof MethodReferenceExpr method)
                || ProjectDeclarations.of(method).find(method.getScope().toString(), method).orElse(null) != contract
                || !(collector.getArgument(1) instanceof MethodCallExpr identity) || !identity.getArguments().isEmpty()
                || !staticCall(identity, "java.util.function.Function", "identity")) {
            return Optional.empty();
        }
        return Optional.of(method.getIdentifier());
    }

    private static boolean staticCall(MethodCallExpr call, String owner, String name) {
        if (!call.getNameAsString().equals(name) || Types.isDeclaredInProject(call)) {
            return false;
        }
        return MethodCalls.isStaticCallOn(call, owner) || call.getScope().isEmpty()
                && call.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> item.isStatic() && item.getNameAsString().equals(item.isAsterisk() ? owner : owner + "." + name));
    }
}
