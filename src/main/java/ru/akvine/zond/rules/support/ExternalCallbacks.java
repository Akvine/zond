package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.modules.ModuleProvidesDirective;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlParser;

/** Внешние вызовы привязаны к классу и сигнатуре. Одноимённые методы других типов не являются корнями. */
public final class ExternalCallbacks {
    public record Signature(String method, List<String> parameters) {
        public boolean matches(MethodDeclaration candidate) {
            if (!method.equals(candidate.getNameAsString())) {
                return false;
            }
            if (parameters == null) {
                return true;
            }
            if (candidate.getParameters().size() != parameters.size()) {
                return false;
            }
            for (int i = 0; i < parameters.size(); i++) {
                Parameter parameter = candidate.getParameter(i);
                String declared = parameter.getTypeAsString().replaceAll("<.*>", "") + (parameter.isVarArgs() ? "[]" : "");
                String expected = parameters.get(i).replace('$', '.');
                if (!expected.equals(declared) && !expected.endsWith("." + declared)) {
                    return false;
                }
            }
            return true;
        }
    }

    private final Map<String, Set<Signature>> signatures = new HashMap<>();
    private final Set<String> providers = new HashSet<>();

    public void index(SourceFile file) {
        for (ModuleProvidesDirective directive : file.nodesOf(ModuleProvidesDirective.class)) {
            directive.getWith().forEach(type -> providers.add(type.asString()));
        }
        for (MethodDeclaration method : file.nodesOf(MethodDeclaration.class)) {
            AnnotationExpr bean = Annotations.find(method, "Bean").orElse(null);
            if (bean == null || !method.getType().isClassOrInterfaceType()) {
                continue;
            }
            for (Expression expression : AnnotationValues.expressions(bean, Set.of("initMethod", "destroyMethod"))) {
                String name = QueryTexts.constant(expression).orElse("");
                if (name.isBlank() || name.startsWith("(")) {
                    continue;
                }
                TypeDeclaration<?> product = ProgrammaticCallbacks.product(method);
                if (product == null) {
                    product = ProjectDeclarations.of(method)
                            .find(method.getType().asClassOrInterfaceType().getNameWithScope(), method).orElse(null);
                }
                if (product == null) {
                    continue;
                }
                for (MethodDeclaration callback : VisibleMethods.of(product, name)) {
                    if (callback.getParameters().isEmpty() && callback.getParentNode().orElse(null)
                            instanceof TypeDeclaration<?> owner) {
                        owner.getFullyQualifiedName().ifPresent(key -> register(key, name, List.of()));
                        ReflectiveCalls.of(file).markBound(expression);
                    }
                }
            }
        }
    }

    public void register(String owner, String name, List<String> types) {
        signatures.computeIfAbsent(owner.replace('$', '.'), ignored -> new HashSet<>()).add(new Signature(name, types));
    }

    public boolean registered(TypeDeclaration<?> owner, MethodDeclaration method) {
        String type = owner.getFullyQualifiedName().orElse("");
        if (providers.contains(type) && method.getNameAsString().equals("provider") && method.isStatic()
                && method.isPublic() && method.getParameters().isEmpty() && !method.getType().isVoidType()) {
            return true;
        }
        return signatures.getOrDefault(type, Set.of()).stream().anyMatch(signature -> signature.matches(method));
    }

    public void read(Path file) {
        if (!file.endsWith("reflect-config.json") && !file.endsWith("reachability-metadata.json")) {
            return;
        }
        try {
            if (Files.size(file) > 1_000_000) {
                return;
            }
            for (YamlNode root : YamlParser.parse(Files.readAllLines(file)).orElse(List.of())) {
                List<YamlNode> types = root.isList() ? root.items() : root.get("reflection").items();
                for (YamlNode type : types) {
                    String owner = type.get("type").isScalar() ? type.get("type").text() : type.get("name").text();
                    if (owner.isBlank()) {
                        continue;
                    }
                    for (YamlNode method : type.get("methods").items()) {
                        YamlNode parameters = method.get("parameterTypes");
                        List<String> names = parameters.exists()
                                ? parameters.items().stream().map(YamlNode::text).toList() : null;
                        register(owner, method.get("name").text(), names);
                    }
                }
            }
        } catch (IOException ignored) {
            // Отсутствующая конфигурация не доказывает вызов.
        }
    }
}
