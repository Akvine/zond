package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters;
import com.github.javaparser.ast.type.TypeParameter;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Модель выводимого значения. Для Box<A> и Box<B> содержимое определяется независимо. */
public record RenderShape(Kind kind, TypeDeclaration<?> declaration, List<RenderShape> arguments) {
    public static final RenderShape UNKNOWN = new RenderShape(Kind.UNKNOWN, null, List.of());

    public enum Kind {
        UNKNOWN, MODEL, ELEMENTS, MAP, ARRAY, OPTIONAL
    }

    public RenderShape {
        arguments = List.copyOf(arguments);
    }

    public static RenderShape model(TypeDeclaration<?> owner) {
        return new RenderShape(Kind.MODEL, owner, List.of());
    }

    public static RenderShape array(RenderShape element) {
        return new RenderShape(Kind.ARRAY, null, List.of(element));
    }

    public RenderShape argument(int index) {
        return index < arguments.size() ? arguments.get(index) : UNKNOWN;
    }

    public Map<String, RenderShape> bindings() {
        if (arguments.isEmpty() || !(declaration instanceof NodeWithTypeParameters<?> owner)) {
            return Map.of();
        }
        List<TypeParameter> parameters = owner.getTypeParameters();
        if (parameters.size() != arguments.size()) {
            return Map.of();
        }
        Map<String, RenderShape> result = new HashMap<>(parameters.size());
        for (int i = 0; i < parameters.size(); i++) {
            result.put(parameters.get(i).getNameAsString(), arguments.get(i));
        }
        return result;
    }

    /** Не вызываем структурное сравнение деревьев JavaParser. */
    public boolean same(RenderShape other) {
        if (this == other) {
            return true;
        }
        if (declaration != other.declaration || kind != other.kind || arguments.size() != other.arguments.size()) {
            return false;
        }
        for (int i = 0; i < arguments.size(); i++) {
            if (!argument(i).same(other.argument(i))) {
                return false;
            }
        }
        return true;
    }
}
