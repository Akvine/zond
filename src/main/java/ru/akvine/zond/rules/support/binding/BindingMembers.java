package ru.akvine.zond.rules.support.binding;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.support.Constraints;
import ru.akvine.zond.rules.support.SpringBinding;

import java.beans.Introspector;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Ограничения на полях, геттерах и компонентах record. Аннотация параметра обычного сеттера
 * относится к валидации метода, а не к проверке связанного объекта. */
public final class BindingMembers {
    private static final Set<String> MAPS = Set.of("Map", "HashMap", "LinkedHashMap", "SortedMap", "TreeMap",
            "ConcurrentMap", "ConcurrentHashMap", "NavigableMap");
    private final Map<TypeDeclaration<?>, Map<String, Member>> schemas = new IdentityHashMap<>();
    private final SpringBinding binding;

    public record Member(String name, Type type, List<AnnotationExpr> annotations) {
        public boolean cascade() {
            return annotations.stream().anyMatch(a -> a.getName().getIdentifier().equals("Valid")
                    && Constraints.isBeanValidation(a)) || type.findFirst(AnnotationExpr.class, a ->
                    a.getName().getIdentifier().equals("Valid") && Constraints.isBeanValidation(a)).isPresent();
        }

        public List<AnnotationExpr> constraints() {
            return annotations.stream().filter(Constraints::isConstraint).toList();
        }
    }

    public BindingMembers(SpringBinding binding) {
        this.binding = binding;
    }

    public Map<String, Member> of(TypeDeclaration<?> type) {
        return schemas.computeIfAbsent(type, this::read);
    }

    public TypeDeclaration<?> target(Type type) {
        Type nested = binding.element(type).or(() -> binding.typeArgument(type, MAPS, 1))
                .or(() -> binding.typeArgument(type, Set.of("Optional"), 0)).orElse(type);
        return binding.declaration(nested).filter(owner -> !owner.isEnumDeclaration()).orElse(null);
    }

    public boolean map(Type type) {
        return binding.typeArgument(type, MAPS, 1).isPresent();
    }

    private Map<String, Member> read(TypeDeclaration<?> type) {
        Map<String, Member> members = new LinkedHashMap<>();
        if (type.isRecordDeclaration()) {
            for (Parameter parameter : type.asRecordDeclaration().getParameters()) {
                Map<String, SpringBinding.Property> names = new LinkedHashMap<>();
                binding.addParameter(names, parameter);
                for (SpringBinding.Property property : names.values()) {
                    add(members, property.name(), property.type(), parameter);
                }
            }
        }
        for (FieldDeclaration field : type.getFields()) {
            if (field.isStatic()) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                add(members, variable.getNameAsString(), variable.getType(), field);
            }
        }
        for (MethodDeclaration method : type.getMethods()) {
            if (!method.isStatic() && method.getParameters().isEmpty() && !method.getType().isVoidType()) {
                String name = method.getNameAsString();
                if (name.startsWith("get") && name.length() > 3) {
                    add(members, Introspector.decapitalize(name.substring(3)), method.getType(), method);
                } else if (name.startsWith("is") && name.length() > 2 && method.getType().isPrimitiveType()
                        && method.getTypeAsString().equals("boolean")) {
                    add(members, Introspector.decapitalize(name.substring(2)), method.getType(), method);
                }
            }
        }
        return members;
    }

    private void add(Map<String, Member> members, String name, Type type, NodeWithAnnotations<?> declaration) {
        List<AnnotationExpr> annotations = new ArrayList<>(declaration.getAnnotations());
        annotations.addAll(type.getAnnotations());
        String key = ConfigKeys.normalize(name);
        Member previous = members.get(key);
        if (previous != null) {
            annotations.addAll(previous.annotations());
        }
        members.put(key, new Member(name, type, List.copyOf(annotations)));
    }
}
