package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Для перевода строки важен вид значения в данном месте, включая возможное обратное преобразование. */
public final class LogEncoding {
    private static final Set<String> HEX_OPTIONS = Set.of("withDelimiter", "withPrefix", "withSuffix");
    private static final int MAX_LINKS = 12;

    private LogEncoding() {
    }

    public static Optional<List<Expression>> inputs(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        Expression scope = call.getScope().orElse(null);
        Expression input = call.getArgument(0);
        if (name.equals("encode") && LibrarySymbols.on(call, "java.net.URLEncoder")) {
            return Optional.of(List.of());
        }
        if (name.equals("decode") && LibrarySymbols.on(call, "java.net.URLDecoder")) {
            return Optional.of(List.of(original(input, "encode", "java.net.URLEncoder")));
        }
        if (scope == null) {
            return Optional.empty();
        }
        if (name.equals("encodeToString") || name.equals("encode")) {
            MethodCallExpr factory = encoder(scope);
            if (factory != null) {
                return Optional.of(singleLine(factory) || call.getArguments().size() == 2 ? List.of() : List.of(input));
            }
        }
        if (name.equals("decode") && EncodingTransfers.base64(scope, false)) {
            if (call.getArguments().size() == 2) {
                return Optional.of(List.of());
            }
            Expression value = new LocalDefinitions(input).source(input);
            if (value instanceof MethodCallExpr encoded && !encoded.getArguments().isEmpty()
                    && (encoded.getNameAsString().equals("encode") || encoded.getNameAsString().equals("encodeToString"))
                    && encoded.getScope().map(LogEncoding::encoder).isPresent()) {
                return Optional.of(List.of(encoded.getArgument(0)));
            }
            return Optional.of(List.of(input));
        }
        if (name.equals("formatHex") && (call.getArguments().size() == 1 || call.getArguments().size() == 3)) {
            return hexOptions(scope);
        }
        if (name.equals("parseHex") && hexOptions(scope).isPresent()) {
            Expression value = new LocalDefinitions(input).source(input);
            if (value instanceof MethodCallExpr format && format.getNameAsString().equals("formatHex")
                    && !format.getArguments().isEmpty() && format.getScope().flatMap(LogEncoding::hexOptions).isPresent()) {
                return Optional.of(List.of(format.getArgument(0)));
            }
            return Optional.of(List.of(input));
        }
        if (name.equals("wrap") && (LibrarySymbols.on(call, "java.nio.ByteBuffer")
                || LibrarySymbols.on(call, "java.nio.CharBuffer"))) {
            return Optional.of(List.of(input));
        }
        if ((name.equals("encode") || name.equals("decode")) && EncodingTransfers.charset(scope)) {
            EncodingTransfers transfer = EncodingTransfers.of(call);
            if (transfer.input() != null) {
                return Optional.of(List.of(transfer.input()));
            }
        }
        if (name.equals("toString") && LibrarySymbols.on(call, "java.util.Arrays") && bytes(input)) {
            return Optional.of(List.of());
        }
        return Optional.empty();
    }

    public static Expression original(Expression input, String method, String owner) {
        Expression value = new LocalDefinitions(input).source(input);
        if (value instanceof MethodCallExpr encoding && encoding.getNameAsString().equals(method)
                && !encoding.getArguments().isEmpty() && LibrarySymbols.on(encoding, owner)) {
            return encoding.getArgument(0);
        }
        return input;
    }

    public static boolean bytes(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        return value instanceof MethodCallExpr call && call.getNameAsString().equals("getBytes")
                && call.getScope().filter(LoggedText::string).isPresent()
                || LibraryTypes.declared(input).filter(type -> type.isArrayType()
                && type.asArrayType().getComponentType().asString().equals("byte")).isPresent();
    }

    public static MethodCallExpr encoder(Expression scope) {
        LocalDefinitions definitions = new LocalDefinitions(scope);
        Expression value = definitions.source(scope);
        for (int step = 0; step < MAX_LINKS && value instanceof MethodCallExpr call; step++) {
            if (call.getNameAsString().equals("withoutPadding") && call.getScope().isPresent()) {
                value = definitions.source(call.getScope().get());
                continue;
            }
            return switch (call.getNameAsString()) {
                case "getEncoder", "getUrlEncoder", "getMimeEncoder" ->
                        LibrarySymbols.on(call, "java.util.Base64") ? call : null;
                default -> null;
            };
        }
        return null;
    }

    /** MIME вставляет разделитель каждые N символов, длина блока округляется вниз до кратной четырём. */
    public static boolean singleLine(MethodCallExpr factory) {
        if (!factory.getNameAsString().equals("getMimeEncoder")) {
            return true;
        }
        if (factory.getArguments().size() != 2) {
            return false;
        }
        Long width = ConstantOperations.number(factory.getArgument(0));
        if (width != null && width < 4) {
            return true;
        }
        Expression separator = factory.getArgument(1);
        Expression value = LocalTypes.initialExpression(separator);
        if (!LocalTypes.isolatedInitializer(value, separator)) {
            return false;
        }
        if (value instanceof ArrayCreationExpr array) {
            value = array.getInitializer().orElse(null);
        }
        if (!(value instanceof ArrayInitializerExpr bytes)) {
            return false;
        }
        for (Expression item : bytes.getValues()) {
            Long code = ConstantOperations.number(item);
            if (code == null || code.byteValue() == '\r' || code.byteValue() == '\n') {
                return false;
            }
        }
        return true;
    }

    /** Цифры HexFormat безопасны. В текст попадают последние префикс, суффикс и разделитель. */
    public static Optional<List<Expression>> hexOptions(Expression scope) {
        Set<String> seen = new HashSet<>();
        List<Expression> inputs = new ArrayList<>();
        LocalDefinitions definitions = new LocalDefinitions(scope);
        Expression current = definitions.source(scope);
        for (int step = 0; step < MAX_LINKS && current instanceof MethodCallExpr call; step++) {
            String name = call.getNameAsString();
            if ((name.equals("of") || name.equals("ofDelimiter")) && LibrarySymbols.on(call, "java.util.HexFormat")) {
                if (name.equals("ofDelimiter") && !call.getArguments().isEmpty() && !seen.contains("withDelimiter")) {
                    inputs.add(call.getArgument(0));
                }
                return Optional.of(inputs);
            }
            if (HEX_OPTIONS.contains(name) && call.getArguments().size() == 1) {
                if (seen.add(name)) {
                    inputs.add(call.getArgument(0));
                }
            } else if (!name.equals("withLowerCase") && !name.equals("withUpperCase")) {
                return Optional.empty();
            }
            if (call.getScope().isEmpty()) {
                return Optional.empty();
            }
            current = definitions.source(call.getScope().get());
        }
        return Optional.empty();
    }
}
