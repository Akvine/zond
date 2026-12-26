package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Set;

/** Путь Spring BeanWrapper. Отсутствие вложенного свойства проверяем у известного конечного типа. */
public final class BeanPropertyPath {
    private static final Set<String> LISTS = Set.of("List", "LinkedList", "ArrayList");
    private static final Set<String> MAPS = Set.of("Map", "HashMap", "LinkedHashMap", "TreeMap");
    private static final int MAX_DEPTH = 16;

    private BeanPropertyPath() {
    }

    public static boolean possible(BeanProperties root, String path) {
        BeanProperties owner = root;
        int offset = 0;
        for (int step = 0; step < MAX_DEPTH && offset < path.length(); step++) {
            int end = offset;
            while (end < path.length() && path.charAt(end) != '.' && path.charAt(end) != '[') {
                end++;
            }
            if (end == offset) {
                return true;
            }
            String name = path.substring(offset, end);
            if (!owner.readable().containsKey(name)) {
                name = alternateCase(name);
                if (!owner.readable().containsKey(name)) {
                    return false;
                }
            }
            Type type = owner.propertyTypes().get(name);
            while (end < path.length() && path.charAt(end) == '[') {
                int closing = path.indexOf(']', end + 1);
                if (closing < 0 || type == null) {
                    return true;
                }
                type = elementType(type);
                end = closing + 1;
            }
            if (end == path.length() || path.charAt(end) != '.' || type == null || !type.isClassOrInterfaceType()) {
                return true;
            }
            String nested = type.asClassOrInterfaceType().getNameWithScope();
            TypeDeclaration<?> declaration = ProjectDeclarations.of(type).find(nested, type).orElse(null);
            if (!(declaration instanceof RecordDeclaration)
                    && !(declaration instanceof ClassOrInterfaceDeclaration object && object.isFinal())) {
                return true;
            }
            owner = BeanProperties.of(declaration).orElse(null);
            if (owner == null) {
                return true;
            }
            offset = end + 1;
        }
        return true;
    }

    private static String alternateCase(String name) {
        char first = name.charAt(0);
        char alternate = Character.isUpperCase(first) ? Character.toLowerCase(first) : Character.toUpperCase(first);
        return alternate + name.substring(1);
    }

    private static Type elementType(Type type) {
        if (type.isArrayType()) {
            return type.asArrayType().getComponentType();
        }
        if (!type.isClassOrInterfaceType()) {
            return null;
        }
        String name = type.asClassOrInterfaceType().getNameAsString();
        if (!LISTS.contains(name) && !MAPS.contains(name)) {
            return null;
        }
        String owner = type.asClassOrInterfaceType().getNameWithScope();
        if (owner.contains(".") ? !owner.equals("java.util." + name)
                : ProjectDeclarations.of(type).find(name, type).isPresent()) {
            return null;
        }
        return LibraryTypes.argument(type, MAPS.contains(name) ? 1 : 0).orElse(null);
    }
}
