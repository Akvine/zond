package ru.akvine.zond.rules.support.binding;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.DynamicPropertyKeys;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.ValuePlaceholders;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** env.getProperty(env.getProperty("selector")) читает значение selector как имя второго ключа. */
public final class IndirectPropertyKeys {
    private final PropertyDefinitions properties;
    private final ProjectClasses classes;
    private final Set<String> candidates;

    public IndirectPropertyKeys(PropertyDefinitions properties, ProjectClasses classes, Set<String> candidates) {
        this.properties = properties;
        this.classes = classes;
        this.candidates = candidates;
    }

    public boolean record(Expression key, Path reader, boolean spring, PropertyReadNames reads) {
        if (key instanceof MethodCallExpr call && DynamicPropertyKeys.source(call)
                && DynamicPropertyKeys.springEnvironment(call) && !call.getArguments().isEmpty()) {
            String name = call.getNameAsString();
            Optional<String> value = AnnotationValues.text(LocalTypes.initialExpression(call.getArgument(0)), classes);
            if (value.isEmpty()) {
                return false;
            }
            if (name.equals("getProperty") || name.equals("getRequiredProperty")) {
                follow(value.get(), reader, spring, reads);
                return true;
            }
            if (name.equals("resolvePlaceholders") || name.equals("resolveRequiredPlaceholders")) {
                return injected(value.get(), reader, spring, reads);
            }
            return false;
        }
        Node declared = LocalTypes.findDeclaration(key).orElse(null);
        if (declared instanceof VariableDeclarator variable) {
            declared = variable.getParentNode().orElse(null);
        }
        if (declared instanceof NodeWithAnnotations<?> target) {
            for (AnnotationExpr annotation : target.getAnnotations()) {
                if (ValuePlaceholders.isValue(annotation)) {
                    return injected(ValuePlaceholders.textOf(annotation, classes), reader, spring, reads);
                }
            }
        }
        return false;
    }

    public boolean injected(String text, Path reader, boolean spring, PropertyReadNames reads) {
        if (!text.contains("${") && !text.contains("#{")) {
            candidate(text, spring, reads);
            return true;
        }
        List<ValuePlaceholders.Part> references = ValuePlaceholders.parts(text, 0, text.length());
        if (!text.startsWith("${") || references.size() != 1 || references.getFirst().end() != text.length() - 1) {
            return false;
        }
        ValuePlaceholders.Part reference = references.getFirst();
        follow(reference.key(), reader, spring, reads);
        if (reference.hasDefault()) {
            candidate(text.substring(reference.fallbackStart(), reference.end()), spring, reads);
        }
        return true;
    }

    public void follow(String selector, Path reader, boolean spring, PropertyReadNames reads) {
        reads.add(selector, true);
        for (ConfigFile file : properties.files(selector, reader)) {
            for (ConfigProperty property : file.properties()) {
                if (PropertyDefinitions.matches(selector, property.key())) {
                    candidate(property.value(), spring, reads);
                }
            }
        }
    }

    /** В индексе допустимы только имена существующих свойств, без остальных значений конфигурации. */
    public void candidate(String name, boolean spring, PropertyReadNames reads) {
        if (name != null && candidates.contains(ConfigKeys.normalize(name))) {
            reads.add(name, spring);
        }
    }
}
