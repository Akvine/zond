package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.MethodCallExpr;

/** Какие значения допускает проверка. Непустая коллекция вполне может содержать null. */
public enum EmptyPredicates {
    EMPTY, NON_EMPTY, EMPTY_OBJECT, NON_EMPTY_OBJECT,
    ALL_NULL, ANY_NULL, ALL_NOT_NULL, ANY_NOT_NULL,
    ALL_EMPTY, ANY_EMPTY, NONE_EMPTY, ALL_BLANK, ANY_BLANK, NONE_BLANK,
    UNKNOWN;

    private static final String SPRING = "org.springframework.util.";
    private static final String LANG = "org.apache.commons.lang3.";
    private static final String COMMONS = "org.apache.commons.collections4.";
    private static final String COLLECTIONS_3 = "org.apache.commons.collections.";
    private static final String LANG_2 = "org.apache.commons.lang.";

    public static EmptyPredicates resolve(MethodCallExpr call) {
        if (call.getArguments().isEmpty()) {
            return UNKNOWN;
        }
        String method = call.getNameAsString();
        return switch (method) {
            case "isEmpty", "isNotEmpty" -> single(call, method.equals("isEmpty"));
            case "allNull", "anyNull", "allNotNull", "anyNotNull" ->
                    LibrarySymbols.qualified(call, LANG + "ObjectUtils") ? nullTest(method) : UNKNOWN;
            case "isAllEmpty", "isAnyEmpty", "isNoneEmpty", "isAllBlank", "isAnyBlank", "isNoneBlank" ->
                    LibrarySymbols.qualified(call, LANG + "StringUtils") ? textTest(method) : UNKNOWN;
            default -> UNKNOWN;
        };
    }

    private static EmptyPredicates single(MethodCallExpr call, boolean empty) {
        if (call.getArguments().size() != 1) {
            return UNKNOWN;
        }
        if (empty && LibrarySymbols.contract(call, SPRING + "ObjectUtils")
                || LibrarySymbols.qualified(call, LANG + "ObjectUtils")) {
            return empty ? EMPTY_OBJECT : NON_EMPTY_OBJECT;
        }
        if (empty && LibrarySymbols.contract(call, SPRING + "CollectionUtils")
                || LibrarySymbols.qualified(call, COMMONS + "CollectionUtils") || LibrarySymbols.qualified(call, COMMONS + "MapUtils")
                || LibrarySymbols.qualified(call, COLLECTIONS_3 + "CollectionUtils")
                || LibrarySymbols.qualified(call, COLLECTIONS_3 + "MapUtils")
                || LibrarySymbols.qualified(call, LANG + "StringUtils") || LibrarySymbols.qualified(call, LANG + "ArrayUtils")
                || LibrarySymbols.qualified(call, LANG_2 + "StringUtils") || LibrarySymbols.qualified(call, LANG_2 + "ArrayUtils")) {
            return empty ? EMPTY : NON_EMPTY;
        }
        return UNKNOWN;
    }

    private static EmptyPredicates nullTest(String method) {
        return switch (method) {
            case "allNull" -> ALL_NULL;
            case "anyNull" -> ANY_NULL;
            case "allNotNull" -> ALL_NOT_NULL;
            case "anyNotNull" -> ANY_NOT_NULL;
            default -> UNKNOWN;
        };
    }

    private static EmptyPredicates textTest(String method) {
        return switch (method) {
            case "isAllEmpty" -> ALL_EMPTY;
            case "isAnyEmpty" -> ANY_EMPTY;
            case "isNoneEmpty" -> NONE_EMPTY;
            case "isAllBlank" -> ALL_BLANK;
            case "isAnyBlank" -> ANY_BLANK;
            case "isNoneBlank" -> NONE_BLANK;
            default -> UNKNOWN;
        };
    }

    public boolean objectTest() {
        return this == EMPTY_OBJECT || this == NON_EMPTY_OBJECT;
    }

    public boolean sizeTest() {
        return this == EMPTY || this == NON_EMPTY || objectTest();
    }

    public boolean positiveWhenEmpty() {
        return this == EMPTY_OBJECT || this == EMPTY;
    }

    /** Для группы параметров один null определяет результат anyNull, но не allNull. */
    public Boolean resultForNull(int count) {
        return switch (this) {
            case EMPTY_OBJECT, EMPTY, ANY_NULL, ANY_EMPTY, ANY_BLANK -> Boolean.TRUE;
            case NON_EMPTY_OBJECT, NON_EMPTY, ALL_NOT_NULL, NONE_EMPTY, NONE_BLANK -> Boolean.FALSE;
            case ALL_NULL, ALL_EMPTY, ALL_BLANK -> count == 1 ? Boolean.TRUE : null;
            case ANY_NOT_NULL -> count == 1 ? Boolean.FALSE : null;
            default -> null;
        };
    }
}
