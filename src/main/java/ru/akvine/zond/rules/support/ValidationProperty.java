package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Поле или компонент записи. У ключа и значения карты независимые пути каскадной валидации. */
public record ValidationProperty(TypeDeclaration<?> owner, Node location, NodeWithAnnotations<?> annotations,
                                 String name, Type type) {
    private static final Set<String> MAPS = Set.of("Map", "HashMap", "SortedMap", "TreeMap",
            "LinkedHashMap", "NavigableMap", "ConcurrentMap", "ConcurrentHashMap", "EnumMap");

    public record Cascade(NodeWithAnnotations<?> member, ClassOrInterfaceType slot) {
        public ValidationGroups groups(ValidationGroups selected) {
            return selected.converted(member).converted(slot);
        }
    }

    public record Target(ClassOrInterfaceType use, TypeDeclaration<?> declaration, List<Cascade> paths) {
        public boolean cascaded() {
            return !paths.isEmpty();
        }

        public ValidationGroups groups(ValidationGroups inherited) {
            if (paths.isEmpty()) {
                return inherited;
            }
            if (paths.size() == 1) {
                return paths.getFirst().groups(inherited);
            }
            Set<String> combined = new HashSet<>();
            for (Cascade path : paths) {
                combined.addAll(path.groups(inherited).names());
            }
            return new ValidationGroups(combined);
        }
    }

    public static List<ValidationProperty> of(TypeDeclaration<?> owner) {
        List<ValidationProperty> result = new ArrayList<>();
        if (owner instanceof RecordDeclaration record) {
            for (Parameter component : record.getParameters()) {
                result.add(new ValidationProperty(owner, component, component, component.getNameAsString(),
                        component.getType()));
            }
        }
        for (FieldDeclaration field : owner.getFields()) {
            if (!field.isStatic()) {
                for (VariableDeclarator member : field.getVariables()) {
                    Node location = field.getVariables().size() == 1 ? field : member;
                    result.add(new ValidationProperty(owner, location, field, member.getNameAsString(), member.getType()));
                }
            }
        }
        return result;
    }

    public List<Target> targets(ProjectClasses classes) {
        List<Target> result = new ArrayList<>();
        List<MethodDeclaration> getters = null;
        for (ClassOrInterfaceType use : type.findAll(ClassOrInterfaceType.class)) {
            TypeDeclaration<?> declaration = classes.resolveType(use).orElse(null);
            if (declaration == null || declaration.isEnumDeclaration()) {
                continue;
            }
            if (getters == null) {
                getters = ValidationAccessors.forProperty(owner, name);
            }
            result.add(new Target(use, declaration, paths(use, getters)));
        }
        return result;
    }

    public String position(Target target) {
        ClassOrInterfaceType use = target.use();
        if (use == type) {
            return "полю";
        }
        if (use.getParentNode().orElse(null) instanceof ClassOrInterfaceType container
                && container.getTypeArguments().isPresent() && MAPS.contains(container.getNameAsString())) {
            List<Type> arguments = container.getTypeArguments().orElseThrow();
            if (arguments.size() == 2) {
                if (arguments.getFirst() == use) {
                    return "типу ключей " + container.getNameAsString();
                }
                if (arguments.getLast() == use) {
                    return "типу значений " + container.getNameAsString();
                }
            }
        }
        return "типу элементов '" + use.getNameAsString() + "'";
    }

    public List<Cascade> paths(ClassOrInterfaceType use, List<MethodDeclaration> getters) {
        List<Cascade> result = new ArrayList<>();
        if (Constraints.cascaded(use) || Constraints.cascaded(annotations) && defaultTarget(type, use)) {
            result.add(new Cascade(annotations, use));
        }
        for (MethodDeclaration method : getters) {
            ClassOrInterfaceType slot = matchingSlot(type, method.getType(), use);
            if (slot != null && (Constraints.cascaded(slot)
                    || Constraints.cascaded(method) && defaultTarget(method.getType(), slot))) {
                result.add(new Cascade(method, slot));
            }
        }
        return List.copyOf(result);
    }

    /** @Valid на контейнере применяется к его непосредственным элементам, у Map это значения. */
    public static boolean defaultTarget(Type container, ClassOrInterfaceType use) {
        if (container == use) {
            return true;
        }
        if (container.isArrayType()) {
            return container.asArrayType().getComponentType() == use;
        }
        if (!container.isClassOrInterfaceType()) {
            return false;
        }
        ClassOrInterfaceType named = container.asClassOrInterfaceType();
        if (named.getTypeArguments().isEmpty()) {
            return false;
        }
        List<Type> arguments = named.getTypeArguments().orElseThrow();
        if (MAPS.contains(named.getNameAsString()) && arguments.size() == 2) {
            return arguments.get(1) == use;
        }
        return arguments.size() == 1 && arguments.getFirst() == use;
    }

    /** Аннотация в возвращаемом типе геттера должна находиться на том же уровне и в той же позиции. */
    public static ClassOrInterfaceType matchingSlot(Type field, Type returned, ClassOrInterfaceType use) {
        if (field.isArrayType() && returned.isArrayType()) {
            return matchingSlot(field.asArrayType().getComponentType(), returned.asArrayType().getComponentType(), use);
        }
        if (!field.isClassOrInterfaceType() || !returned.isClassOrInterfaceType()) {
            return null;
        }
        ClassOrInterfaceType first = field.asClassOrInterfaceType();
        ClassOrInterfaceType second = returned.asClassOrInterfaceType();
        if (first == use) {
            return second;
        }
        if (first.getTypeArguments().isEmpty() || second.getTypeArguments().isEmpty()) {
            return null;
        }
        List<Type> left = first.getTypeArguments().orElseThrow();
        List<Type> right = second.getTypeArguments().orElseThrow();
        if (left.size() != right.size()) {
            return null;
        }
        for (int i = 0; i < left.size(); i++) {
            ClassOrInterfaceType slot = matchingSlot(left.get(i), right.get(i), use);
            if (slot != null) {
                return slot;
            }
        }
        return null;
    }
}
