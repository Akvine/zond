package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.ReachingDefinitions;
import ru.akvine.zond.rules.support.SpringBeans;

import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Учитывает точный ключ и способ сборки реестра обработчиков в текущем проекте. */
public final class SpringEnumRegistries {
    private static final Set<String> READS = Set.of("get", "getOrDefault", "containsKey", "containsValue", "size", "isEmpty");
    private static final Result UNKNOWN = new Result(false, "");
    private final Map<ClassOrInterfaceDeclaration, Optional<Registry>> cache = new IdentityHashMap<>();
    private final List<SourceFile> files;

    public record Result(boolean present, String evidence) {
    }

    private record Registry(EnumDeclaration keys, String getter, Set<String> registered, boolean complete) {
    }

    public SpringEnumRegistries(List<SourceFile> files) {
        this.files = files;
    }

    public Result lookup(MethodCallExpr get) {
        if (!(get.getScope().orElse(null) instanceof MethodCallExpr getter)
                || !(getter.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) instanceof VariableDeclarator receiver)
                || !(receiver.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || !field.isFinal() || !RegistryFactory.unconditional(field)
                || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !SpringBeans.isInjectedField(field, owner)) {
            return UNKNOWN;
        }
        ProjectClasses classes = ProjectClasses.of(files);
        ClassOrInterfaceDeclaration facade = receiver.getType().toClassOrInterfaceType().flatMap(classes::resolve).orElse(null);
        if (facade == null) {
            return UNKNOWN;
        }
        Registry registry = cache.computeIfAbsent(facade, type -> discover(type, getter, classes)).orElse(null);
        if (registry == null || !registry.getter().equals(getter.getNameAsString())) {
            return UNKNOWN;
        }
        Expression key = Nodes.unwrap(get.getArgument(0));
        String constant = constant(key, registry.keys());
        if (constant != null && registry.registered().contains(constant) && SpringBeans.isBean(owner)) {
            return new Result(true, "");
        }
        if (!registry.complete()) {
            return UNKNOWN;
        }
        if (constant != null && !registry.registered().contains(constant)) {
            return missing(registry, constant, "");
        }
        if (key instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter parameter
                && parameter.getParentNode().orElse(null) instanceof MethodDeclaration method
                && ReachingDefinitions.of(method).definitionsOf(name)
                .filter(definitions -> definitions.size() == 1 && definitions.iterator().next() == parameter).isPresent()) {
            int index = method.getParameters().indexOf(parameter);
            for (CallGraph.Call call : CallGraph.incoming(files).uniqueCallsTo(method)) {
                if (index < 0 || call.site().getArguments().size() <= index) {
                    continue;
                }
                String supplied = constant(call.site().getArgument(index), registry.keys());
                if (supplied != null && !registry.registered().contains(supplied)) {
                    String caller = call.caller().findAncestor(ClassOrInterfaceDeclaration.class)
                            .map(type -> type.getNameAsString() + ".").orElse("") + call.caller().getNameAsString();
                    return missing(registry, supplied, " Ключ передаётся из " + caller + "().");
                }
            }
        }
        return UNKNOWN;
    }

    private Result missing(Registry registry, String key, String caller) {
        return new Result(false, " Среди найденных компонентов нет обработчика для "
                + registry.keys().getNameAsString() + "." + key + "." + caller);
    }

    private Optional<Registry> discover(ClassOrInterfaceDeclaration facade, MethodCallExpr getter, ProjectClasses classes) {
        RegistryFactory factory = RegistryFactory.find(classes, facade, getter).orElse(null);
        if (factory == null || !readOnly(factory.construction(), getter.getNameAsString())) {
            return Optional.empty();
        }
        Set<String> registered = new HashSet<>();
        boolean complete = true;
        for (ClassOrInterfaceDeclaration type : classes.all()) {
            if (type.isAbstract() || type.isInterface() || ExecutionSources.test(classes.fileOf(type))
                    || !SpringBeans.isBean(type) || ProjectDeclarations.of(type).ancestors(type).stream()
                    .noneMatch(parent -> parent == factory.contract())) {
                continue;
            }
            String key = handlerKey(type, factory);
            if (key == null || !RegistryFactory.unconditional(type)) {
                complete = false;
            } else if (!registered.add(key)) {
                return Optional.empty();
            }
        }
        return Optional.of(new Registry(factory.keys(), getter.getNameAsString(), Set.copyOf(registered), complete));
    }

    private String handlerKey(ClassOrInterfaceDeclaration type, RegistryFactory factory) {
        for (MethodDeclaration method : type.getMethodsByName(factory.selector())) {
            if (method.isStatic() || !method.getParameters().isEmpty() || method.getBody().isEmpty()) {
                continue;
            }
            List<Statement> statements = method.getBody().get().getStatements();
            if (statements.size() == 1 && statements.getFirst() instanceof ReturnStmt result) {
                return result.getExpression().map(value -> constant(value, factory.keys())).orElse(null);
            }
        }
        return null;
    }

    private String constant(Expression expression, EnumDeclaration keys) {
        Expression key = LocalTypes.stableLocal(expression).flatMap(VariableDeclarator::getInitializer)
                .map(Nodes::unwrap).orElse(expression);
        if (key instanceof FieldAccessExpr access && access.getScope() instanceof NameExpr owner
                && LocalTypes.findDeclaration(owner).isEmpty()
                && ProjectDeclarations.of(owner).find(owner.getNameAsString(), owner).orElse(null) == keys
                && keys.getEntries().stream().anyMatch(entry -> entry.getNameAsString().equals(access.getNameAsString()))) {
            return access.getNameAsString();
        }
        return null;
    }

    private boolean readOnly(ObjectCreationExpr construction, String getter) {
        String facade = construction.getType().getNameAsString();
        for (SourceFile file : files) {
            if (ExecutionSources.test(file)) {
                continue;
            }
            for (ObjectCreationExpr creation : file.nodesOf(ObjectCreationExpr.class)) {
                if (creation != construction && creation.getType().getNameAsString().equals(facade)) {
                    return false;
                }
            }
            for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
                if (!call.getNameAsString().equals(getter)) {
                    continue;
                }
                if (!(call.getParentNode().orElse(null) instanceof MethodCallExpr use)
                        || use.getScope().orElse(null) != call || !READS.contains(use.getNameAsString())) {
                    return false;
                }
            }
            for (MethodReferenceExpr reference : file.nodesOf(MethodReferenceExpr.class)) {
                if (reference.getIdentifier().equals(getter)) {
                    return false;
                }
            }
        }
        return true;
    }
}
