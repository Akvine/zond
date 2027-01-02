package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Декодирование одной строки. Чтение из потока, файла или изменяемого массива не эквивалентно второму чтению. */
public record Decoding(String operation, Node decoder, String resultType) {
    private static final Set<String> JSON = Set.of("readTree", "readValue", "fromJson");
    private static final Set<String> DECODERS = Set.of("getDecoder", "getUrlDecoder", "getMimeDecoder");
    private static final Set<String> MAPPERS = Set.of("com.fasterxml.jackson.databind.ObjectMapper",
            "com.fasterxml.jackson.databind.ObjectReader", "com.fasterxml.jackson.databind.json.JsonMapper",
            "tools.jackson.databind.ObjectMapper", "tools.jackson.databind.ObjectReader",
            "tools.jackson.databind.json.JsonMapper");

    public static Decoding of(MethodCallExpr site) {
        String name = site.getNameAsString();
        if (site.getScope().isEmpty() || site.getArguments().isEmpty()
                || !name.equals("parseHex") && !name.equals("decode") && !JSON.contains(name)) {
            return null;
        }
        Expression scope = Nodes.unwrap(site.getScope().get());
        if (name.equals("decode") || name.equals("parseHex")) {
            if (site.getArguments().size() != 1
                    || !(LocalTypes.initialExpression(scope) instanceof MethodCallExpr factory)
                    || !factory.getArguments().isEmpty()) {
                return null;
            }
            if (name.equals("decode") && DECODERS.contains(factory.getNameAsString())
                    && LibrarySymbols.on(factory, "java.util.Base64")) {
                return new Decoding("Base64." + factory.getNameAsString() + "().decode", null, "");
            }
            if (name.equals("parseHex") && factory.getNameAsString().equals("of")
                    && LibrarySymbols.on(factory, "java.util.HexFormat")) {
                return new Decoding("HexFormat.parseHex", null, "");
            }
            return null;
        }
        if (site.getArguments().size() > 2 || !(scope.isNameExpr()
                || scope.isFieldAccessExpr() && scope.asFieldAccessExpr().getScope().isThisExpr())) {
            return null;
        }
        Node decoder = LocalTypes.aliasRoot(scope).orElse(null);
        if (decoder == null || ConstantValues.isReassigned(decoder) || decoder instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration field && !field.isFinal()) {
            return null;
        }
        boolean gson = name.equals("fromJson");
        if (gson ? !LibraryTypes.isType(scope, "com.google.gson.Gson")
                : MAPPERS.stream().noneMatch(owner -> LibraryTypes.isType(scope, owner))) {
            return null;
        }
        String type = "";
        if (site.getArguments().size() == 2) {
            if (!site.getArgument(1).isClassExpr() || name.equals("readTree")) {
                return null;
            }
            type = site.getArgument(1).asClassExpr().getType().asString();
        } else if (gson || name.equals("readValue") && !LocalTypes.typeOf(scope).orElse("").equals("ObjectReader")) {
            return null;
        }
        return new Decoding((gson ? "Gson." : "Jackson.") + name, decoder, type);
    }

    public boolean same(Decoding other) {
        return decoder == other.decoder && operation.equals(other.operation) && resultType.equals(other.resultType);
    }

    public boolean unchanged(Node region) {
        return decoder == null || region.findFirst(MethodCallExpr.class, call ->
                !JSON.contains(call.getNameAsString()) && call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == decoder
                        || call.getArguments().stream().anyMatch(arg -> LocalTypes.aliasRoot(arg).orElse(null) == decoder))
                .isEmpty();
    }
}
