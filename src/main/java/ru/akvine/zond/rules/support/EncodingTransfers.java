package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;

import java.util.Set;

/** Возвращаемое значение JDK-кодировщика. Счётчик байтов и описание ByteBuffer не раскрывают содержимое. */
public record EncodingTransfers(Kind kind, Expression input) {
    public enum Kind {
        VALUE, BYTE_BUFFER, COUNT, UNKNOWN
    }

    private static final EncodingTransfers UNKNOWN = new EncodingTransfers(Kind.UNKNOWN, null);
    private static final EncodingTransfers COUNT = new EncodingTransfers(Kind.COUNT, null);
    private static final Set<String> ENCODERS = Set.of("getEncoder", "getUrlEncoder", "getMimeEncoder");
    private static final Set<String> DECODERS = Set.of("getDecoder", "getUrlDecoder", "getMimeDecoder");

    public static EncodingTransfers of(MethodCallExpr method) {
        String name = method.getNameAsString();
        if (name.equals("array") && method.getArguments().isEmpty() && method.getScope().isPresent()) {
            EncodingTransfers buffer = buffer(method.getScope().get(), 0);
            return buffer.kind() == Kind.BYTE_BUFFER ? value(buffer.input()) : UNKNOWN;
        }
        if (method.getArguments().isEmpty()) {
            return UNKNOWN;
        }
        return switch (name) {
            case "encode", "decode" -> transform(method, 0);
            case "formatHex" -> formattedHex(method);
            case "decodeHex", "encodeHex" -> LibrarySymbols.qualified(method, "org.apache.commons.codec.binary.Hex")
                    ? value(method.getArgument(0)) : UNKNOWN;
            case "decodeBase64", "encodeBase64URLSafeString" ->
                    LibrarySymbols.qualified(method, "org.apache.commons.codec.binary.Base64")
                            ? value(method.getArgument(0)) : UNKNOWN;
            case "encodeToUrlSafeString", "decodeFromString", "decodeFromUrlSafeString", "decodeFromUrlSafe" ->
                    LibrarySymbols.qualified(method, "org.springframework.util.Base64Utils")
                            ? value(method.getArgument(0)) : UNKNOWN;
            case "encodePath", "encodePathSegment", "encodeQuery", "encodeQueryParam", "encodeFragment" ->
                    LibrarySymbols.qualified(method, "org.springframework.web.util.UriUtils")
                            ? value(method.getArgument(0)) : UNKNOWN;
            case "wrap" -> wrap(method);
            case "parseHex" -> method.getScope().filter(EncodingTransfers::hexFormat).isPresent()
                    ? value(method.getArgument(0)) : UNKNOWN;
            default -> UNKNOWN;
        };
    }

    public static EncodingTransfers formattedHex(MethodCallExpr method) {
        if (method.getScope().filter(EncodingTransfers::hexFormat).isEmpty()) {
            return UNKNOWN;
        }
        int count = method.getArguments().size();
        int source = count == 2 || count == 4 ? 1 : 0;
        return value(method.getArgument(source));
    }

    public static EncodingTransfers value(Expression source) {
        return new EncodingTransfers(Kind.VALUE, source);
    }

    public static EncodingTransfers wrap(MethodCallExpr method) {
        if (LibrarySymbols.on(method, "java.nio.ByteBuffer")) {
            return new EncodingTransfers(Kind.BYTE_BUFFER, method.getArgument(0));
        }
        return LibrarySymbols.on(method, "java.nio.CharBuffer") ? value(method.getArgument(0)) : UNKNOWN;
    }

    public static EncodingTransfers transform(MethodCallExpr method, int depth) {
        boolean encode = method.getNameAsString().equals("encode");
        Expression argument = method.getArgument(0);
        if (LibrarySymbols.on(method, encode ? "java.net.URLEncoder" : "java.net.URLDecoder")
                || LibrarySymbols.qualified(method, "org.springframework.web.util.UriUtils")
                || LibrarySymbols.qualified(method, "org.springframework.util.Base64Utils")) {
            return value(argument);
        }
        Expression scope = method.getScope().orElse(null);
        if (scope == null) {
            return UNKNOWN;
        }
        if (base64(scope, encode)) {
            if (method.getArguments().size() == 2) {
                return COUNT;
            }
            EncodingTransfers source = buffer(argument, depth);
            return source.kind() == Kind.BYTE_BUFFER ? source : value(argument);
        }
        if (charset(scope)) {
            if (encode) {
                return new EncodingTransfers(Kind.BYTE_BUFFER, argument);
            }
            EncodingTransfers source = buffer(argument, depth);
            return value(source.kind() == Kind.BYTE_BUFFER ? source.input() : argument);
        }
        return UNKNOWN;
    }

    public static EncodingTransfers buffer(Expression source, int depth) {
        if (depth >= 8) {
            return UNKNOWN;
        }
        Expression current = LocalTypes.initialExpression(source);
        if (current instanceof MethodCallExpr call && !call.getArguments().isEmpty()) {
            return switch (call.getNameAsString()) {
                case "wrap" -> wrap(call);
                case "encode", "decode" -> transform(call, depth + 1);
                default -> UNKNOWN;
            };
        }
        return LibraryTypes.declared(current).filter(type -> LibraryTypes.compatible(type, "java.nio.ByteBuffer"))
                .map(type -> new EncodingTransfers(Kind.BYTE_BUFFER, current)).orElse(UNKNOWN);
    }

    public static boolean base64(Expression scope, boolean encode) {
        Expression receiver = LocalTypes.initialExpression(scope);
        if (receiver instanceof MethodCallExpr factory
                && (encode ? ENCODERS : DECODERS).contains(factory.getNameAsString())
                && LibrarySymbols.on(factory, "java.util.Base64")) {
            return true;
        }
        String nested = encode ? "Encoder" : "Decoder";
        Type type = LibraryTypes.declared(scope).orElse(null);
        if (type instanceof ClassOrInterfaceType named && named.getNameAsString().equals(nested)) {
            if (named.getScope().isPresent()) {
                return LibraryTypes.compatible(named.getScope().get(), "java.util.Base64");
            }
            return LibraryTypes.imported(scope, "java.util.Base64." + nested, nested);
        }
        return LibraryTypes.isType(receiver, "java.util.Base64." + nested);
    }

    public static boolean charset(Expression scope) {
        Expression receiver = LocalTypes.initialExpression(scope);
        if (LibrarySymbols.constantOwner(receiver, "java.nio.charset.StandardCharsets")) {
            return true;
        }
        if (receiver instanceof MethodCallExpr call && LibrarySymbols.on(call, "java.nio.charset.Charset")) {
            return call.getNameAsString().equals("forName") || call.getNameAsString().equals("defaultCharset");
        }
        return LibraryTypes.isType(scope, "java.nio.charset.Charset");
    }

    public static boolean hexFormat(Expression scope) {
        Expression receiver = LocalTypes.initialExpression(scope);
        return receiver instanceof MethodCallExpr call && LibrarySymbols.on(call, "java.util.HexFormat")
                || LibraryTypes.isType(scope, "java.util.HexFormat");
    }
}
