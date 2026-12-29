package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;

import java.util.HashSet;
import java.util.Set;

/** Контракт Spring Data QueryMethod. Имена классов приложения не заменяют служебные типы библиотеки. */
public final class RepositoryPagination {
    private static final String DOMAIN = "org.springframework.data.domain.";
    private static final Set<String> SPECIAL = Set.of("Pageable", "PageRequest", "Limit", "Sort",
            "ScrollPosition", "OffsetScrollPosition", "KeysetScrollPosition");
    private static final Set<String> EXACT = Set.of("Pageable", "Sort", "Limit", "ScrollPosition");
    private static final Set<String> DOMAIN_RESULTS = Set.of("Page", "PageImpl", "Slice", "SliceImpl", "Window");
    private static final Set<String> NOT_PAGED = Set.of("Set", "Collection", "Map", "SortedSet", "HashSet", "Iterator");
    private static final Set<String> SCALAR = Set.of("String", "Integer", "Long", "Boolean", "Double", "Object", "Iterable");

    private RepositoryPagination() {
    }

    public static String special(Type type) {
        if (!(type instanceof ClassOrInterfaceType named)) {
            return "";
        }
        String name = named.getNameAsString();
        if (SPECIAL.contains(name) && LibraryTypes.compatible(type, DOMAIN + name)) {
            return name;
        }
        return switch (name) {
            case "JpaSort" -> LibraryTypes.isType(type, "org.springframework.data.jpa.domain.JpaSort") ? name : "";
            case "QSort", "QPageRequest" -> LibraryTypes.isType(type, "org.springframework.data.querydsl." + name) ? name : "";
            default -> "";
        };
    }

    public static Type result(Type type) {
        if (!(type instanceof ClassOrInterfaceType named) || named.getTypeArguments().isEmpty()) {
            return type;
        }
        String name = named.getNameAsString();
        boolean wrapper = switch (name) {
            case "Optional" -> LibraryTypes.compatible(type, "java.util.Optional");
            case "Future", "CompletableFuture" -> LibraryTypes.compatible(type, "java.util.concurrent." + name);
            default -> false;
        };
        return wrapper ? LibraryTypes.argument(type, 0).orElse(type) : type;
    }

    public static String problem(MethodDeclaration method, ClassOrInterfaceDeclaration repository) {
        Set<String> types = new HashSet<>();
        for (Parameter parameter : method.getParameters()) {
            String type = special(parameter.getType());
            if (!type.isEmpty() && !types.add(type) && EXACT.contains(type)) {
                return "несколько параметров " + type + ". Оставьте один параметр этого типа.";
            }
        }
        boolean paged = types.contains("Pageable") || types.contains("PageRequest") || types.contains("QPageRequest");
        boolean sorted = types.contains("Sort") || types.contains("JpaSort") || types.contains("QSort");
        if (paged && (sorted || types.contains("Limit"))) {
            return "Pageable уже задаёт размер страницы и сортировку. Уберите отдельный параметр "
                    + (sorted ? "Sort" : "Limit") + ".";
        }
        Type result = result(method.getType());
        String name = LocalTypes.typeName(result);
        boolean domain = DOMAIN_RESULTS.contains(name) && LibraryTypes.compatible(result, DOMAIN + name);
        if (!paged && domain && (name.equals("Page") || name.equals("PageImpl"))) {
            return "для результата Page нужен параметр Pageable.";
        }
        boolean window = domain && name.equals("Window");
        boolean position = types.contains("ScrollPosition") || types.contains("OffsetScrollPosition")
                || types.contains("KeysetScrollPosition");
        if (window && !position && !paged) {
            return "для Window нужен параметр ScrollPosition или Pageable.";
        }
        // QueryMethod проверяет форму результата по точному типу параметра, в отличие от поиска Pageable.
        if (types.contains("ScrollPosition") && !window && (domain || collection(result, name)
                || scalar(result, name, repository))) {
            return "методу с параметром ScrollPosition нужен результат Window.";
        }
        if (types.contains("Pageable") && !domain && scalar(result, name, repository)) {
            return "тип результата " + result.asString() + " несовместим с параметром Pageable."
                    + " Верните List, Page или Slice, либо уберите Pageable.";
        }
        return "";
    }

    public static boolean collection(Type type, String name) {
        return name.equals("Stream") && LibraryTypes.compatible(type, "java.util.stream.Stream")
                || name.equals("List") && LibraryTypes.compatible(type, "java.util.List");
    }

    public static boolean scalar(Type type, String name, ClassOrInterfaceDeclaration repository) {
        if (type.isArrayType() || type.isPrimitiveType() || type.isVoidType()
                || SCALAR.contains(name) && LibraryTypes.compatible(type, "java.lang." + name)
                || NOT_PAGED.contains(name) && LibraryTypes.compatible(type, "java.util." + name)) {
            return true;
        }
        return repository.getExtendedTypes().stream().filter(SpringDataTypes::contract)
                .flatMap(parent -> LibraryTypes.argument(parent, 0).stream())
                .anyMatch(domain -> !domain.isWildcardType() && domain.equals(type)
                        && LibraryTypes.parameter(type, name).isEmpty());
    }
}
