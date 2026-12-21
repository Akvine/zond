package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Constraints;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ValidationRoots {
    private static final Set<String> REQUEST = Set.of("RequestBody", "ModelAttribute", "RequestPart", "Payload");
    private final Map<ClassOrInterfaceDeclaration, List<Parameter>> roots = new IdentityHashMap<>();
    private final Set<ClassOrInterfaceDeclaration> reachable = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<ClassOrInterfaceDeclaration> active = Collections.newSetFromMap(new IdentityHashMap<>());
    private final ProjectClasses classes;
    private boolean annotatedInput;

    public ValidationRoots(List<SourceFile> files) {
        classes = ProjectClasses.of(files);
        Set<ClassOrInterfaceDeclaration> enabled = Collections.newSetFromMap(new IdentityHashMap<>());
        for (SourceFile source : files) {
            for (Parameter parameter : source.nodesOf(Parameter.class)) {
                if (!Constraints.cascaded(parameter) && !Annotations.has(parameter, Constraints.VALIDATED)) {
                    continue;
                }
                annotatedInput = true;
                for (ClassOrInterfaceType candidate : parameter.getType().findAll(ClassOrInterfaceType.class)) {
                    classes.resolve(candidate).ifPresent(type -> {
                        roots.computeIfAbsent(type, ignored -> new ArrayList<>()).add(parameter);
                        if (isActive(parameter)) {
                            enabled.add(type);
                        }
                    });
                }
            }
        }
        collect(roots.keySet(), reachable, false);
        collect(enabled, active, true);
    }

    private boolean isActive(Parameter parameter) {
        return Annotations.hasAny(parameter, REQUEST)
                || parameter.getParentNode().orElse(null) instanceof MethodDeclaration method
                && method.getParentNode().orElse(null) instanceof TypeDeclaration<?> type
                && (Constraints.validated(type) || Annotations.hasAny(type, Set.of("RestController", "Controller")));
    }

    public boolean candidate(ClassOrInterfaceDeclaration type) {
        return annotatedInput ? reachable.contains(type) : constrained(type);
    }

    public boolean conditional(ClassOrInterfaceDeclaration type) {
        return annotatedInput && !active.contains(type);
    }

    public List<Parameter> entries(ClassOrInterfaceDeclaration type) {
        return roots.getOrDefault(type, List.of());
    }

    public static boolean constrained(ClassOrInterfaceDeclaration type) {
        return type.getFields().stream().anyMatch(field -> !field.isStatic() && Constraints.hasAny(field))
                || type.getMethods().stream().anyMatch(method -> !method.isStatic()
                && method.getParameters().isEmpty() && Constraints.hasAny(method));
    }

    private void collect(Set<ClassOrInterfaceDeclaration> initial, Set<ClassOrInterfaceDeclaration> seen,
                         boolean cascadeOnly) {
        Deque<ClassOrInterfaceDeclaration> queue = new ArrayDeque<>(initial);
        while (!queue.isEmpty()) {
            ClassOrInterfaceDeclaration type = queue.removeFirst();
            if (!seen.add(type)) {
                continue;
            }
            type.getExtendedTypes().forEach(parent -> classes.resolve(parent).ifPresent(queue::add));
            for (FieldDeclaration field : type.getFields()) {
                if (field.isStatic()) {
                    continue;
                }
                for (VariableDeclarator variable : field.getVariables()) {
                    for (ClassOrInterfaceType target : variable.getType().findAll(ClassOrInterfaceType.class)) {
                        if (!cascadeOnly || cascaded(type, field, variable, target)) {
                            classes.resolve(target).ifPresent(queue::add);
                        }
                    }
                }
            }
        }
    }

    public static boolean cascaded(ClassOrInterfaceDeclaration owner, FieldDeclaration field,
                                    VariableDeclarator member, ClassOrInterfaceType target) {
        if (Constraints.cascaded(field) || Constraints.cascaded(target)) {
            return true;
        }
        String property = member.getNameAsString();
        String getter = "get" + Character.toUpperCase(property.charAt(0)) + property.substring(1);
        for (MethodDeclaration method : owner.getMethodsByName(getter)) {
            if (method.getParameters().isEmpty() && DirectProperties.directGetter(owner, property, getter)
                    && (Constraints.cascaded(method) || checkedReturn(method.getType(), target))) {
                return true;
            }
        }
        return false;
    }

    private static boolean checkedReturn(Type returnType, ClassOrInterfaceType target) {
        return returnType.findFirst(ClassOrInterfaceType.class, part ->
                part.getNameWithScope().equals(target.getNameWithScope()) && Constraints.cascaded(part)).isPresent();
    }
}
