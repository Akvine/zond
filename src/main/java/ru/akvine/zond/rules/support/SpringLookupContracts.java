package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Set;

/** Контракты Spring, где контекст или изолированный реестр служит источником данных. */
public final class SpringLookupContracts {
    private static final String FACTORY = "org.springframework.beans.factory.support.DefaultListableBeanFactory";
    private static final String READER = "org.springframework.beans.factory.xml.XmlBeanDefinitionReader";
    private static final String LOOKUP = "org.springframework.jdbc.datasource.lookup.DataSourceLookup";
    private static final String BEAN_FACTORY_AWARE = "org.springframework.beans.factory.BeanFactoryAware";
    private static final Set<String> QUERIES = Set.of("getBeansOfType", "getBeansWithAnnotation", "getBeanNamesForType");

    private SpringLookupContracts() {
    }

    public static boolean readsLocalDefinitions(MethodCallExpr lookup) {
        if (!QUERIES.contains(lookup.getNameAsString())) {
            return false;
        }
        VariableDeclarator factory = lookup.getScope().flatMap(LocalTypes::stableLocal).orElse(null);
        if (factory == null || construction(factory, FACTORY) == null) {
            return false;
        }
        Node scope = Nodes.enclosingCallable(lookup).orElse(null);
        return scope != null && scope.findFirst(MethodCallExpr.class, call ->
                call.getNameAsString().equals("loadBeanDefinitions")
                        && call.getBegin().isPresent() && lookup.getBegin().isPresent()
                        && call.getBegin().get().isBefore(lookup.getBegin().get())
                        && !Nodes.isInNestedScope(call, scope) && readerOf(call, factory)).isPresent();
    }

    private static boolean readerOf(MethodCallExpr load, VariableDeclarator factory) {
        Expression receiver = load.getScope().map(Nodes::unwrap).orElse(null);
        ObjectCreationExpr reader;
        if (receiver instanceof ObjectCreationExpr creation && LibraryTypes.isType(creation.getType(), READER)) {
            reader = creation;
        } else {
            VariableDeclarator variable = load.getScope().flatMap(LocalTypes::stableLocal).orElse(null);
            reader = variable == null ? null : construction(variable, READER);
        }
        return reader != null && reader.getArguments().size() == 1
                && LocalTypes.findDeclaration(reader.getArgument(0)).orElse(null) == factory;
    }

    private static ObjectCreationExpr construction(VariableDeclarator variable, String className) {
        return variable.getInitializer().map(Nodes::unwrap).filter(ObjectCreationExpr.class::isInstance)
                .map(ObjectCreationExpr.class::cast).filter(creation -> LibraryTypes.isType(creation.getType(), className))
                .orElse(null);
    }

    public static boolean resolvesDataSource(MethodCallExpr lookup) {
        if (!lookup.getNameAsString().equals("getBean") || lookup.getArguments().size() != 2
                || !(lookup.getArgument(1) instanceof ClassExpr literal)
                || !LibraryTypes.isType(literal.getType(), "javax.sql.DataSource")) {
            return false;
        }
        if (!(Nodes.enclosingCallable(lookup).orElse(null) instanceof MethodDeclaration method)
                || !method.getNameAsString().equals("getDataSource") || method.getParameters().size() != 1
                || !LibraryTypes.isType(method.getParameter(0).getType(), "java.lang.String")
                || LocalTypes.findDeclaration(lookup.getArgument(0)).orElse(null) != method.getParameter(0)
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
            return false;
        }
        return owner.getImplementedTypes().stream().anyMatch(type -> LibraryTypes.isType(type, BEAN_FACTORY_AWARE))
                && owner.getImplementedTypes().stream().anyMatch(type -> isLookup(type));
    }

    private static boolean isLookup(ClassOrInterfaceType type) {
        if (LibraryTypes.isType(type, LOOKUP)) {
            return true;
        }
        return type.getScope().isEmpty() && type.getNameAsString().equals("DataSourceLookup")
                && type.findCompilationUnit().flatMap(unit -> unit.getPackageDeclaration())
                .map(namespace -> namespace.getNameAsString().equals("org.springframework.jdbc.datasource.lookup"))
                .orElse(false);
    }

    public static boolean unrelatedType(Expression receiver) {
        return LibraryTypes.declared(receiver).flatMap(type -> type.toClassOrInterfaceType()).filter(type -> {
            String name = type.getNameAsString();
            if (!SpringContainer.TYPES.contains(name)) {
                return false;
            }
            if (type.getScope().isPresent()) {
                return !type.getNameWithScope().startsWith("org.springframework.");
            }
            if (type.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                    .anyMatch(item -> !item.isAsterisk() && item.getName().getIdentifier().equals(name)
                            && !item.getNameAsString().startsWith("org.springframework."))) {
                return true;
            }
            return ProjectDeclarations.of(type).find(name, type)
                    .filter(declaration -> !declaration.getFullyQualifiedName().orElse("").startsWith("org.springframework."))
                    .filter(declaration -> ProjectDeclarations.declaredParents(declaration).isEmpty()).isPresent();
        }).isPresent();
    }
}
