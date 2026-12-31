package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ElementTypes;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Преобразования неизменяемой строки. Массивы и объекты с изменяемым состоянием переиспользовать нельзя. */
public record TextTransform(Expression input, String operation, boolean defaultLocale) {
    private static final Set<String> SIMPLE = Set.of("trim", "strip", "stripLeading", "stripTrailing",
            "stripIndent", "translateEscapes");
    private static final Set<String> CASE = Set.of("toUpperCase", "toLowerCase");
    private static final Set<String> PARSE = Set.of("parse", "fromString", "valueOf");

    public static boolean candidate(MethodCallExpr call) {
        String name = call.getNameAsString();
        return SIMPLE.contains(name) || CASE.contains(name) || name.equals("replace") || PARSE.contains(name)
                || ConversionKinds.PARSERS.containsKey(name);
    }

    public static TextTransform of(Expression value) {
        if (value instanceof ObjectCreationExpr creation) {
            if (creation.getArguments().size() != 1 || creation.getAnonymousClassBody().isPresent()) {
                return null;
            }
            String owner = ConversionKinds.owner(creation.getType().getNameAsString(), "new");
            if (owner == null || !LibraryTypes.isType(creation.getType(), owner)) {
                return null;
            }
            return onString(creation.getArgument(0), ConversionKinds.label(owner, "new"));
        }
        if (!(value instanceof MethodCallExpr call) || !candidate(call)) {
            return null;
        }
        String name = call.getNameAsString();
        if (stringOperation(call)) {
            return chain(call, "String." + name);
        }
        if (call.getArguments().size() != 1 || !PARSE.contains(name) && !ConversionKinds.PARSERS.containsKey(name)) {
            return null;
        }
        Expression scope = call.getScope().orElse(null);
        String type = scope == null ? ConversionKinds.PARSERS.getOrDefault(name, "")
                : scope.isNameExpr() ? scope.asNameExpr().getNameAsString()
                : scope.isFieldAccessExpr() ? scope.asFieldAccessExpr().getNameAsString() : "";
        String owner = ConversionKinds.owner(type, name);
        if (owner == null || !LibrarySymbols.on(call, owner)) {
            return null;
        }
        return onString(call.getArgument(0), ConversionKinds.label(owner, name));
    }

    public static boolean stringOperation(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return false;
        }
        String name = call.getNameAsString();
        int arity = call.getArguments().size();
        if (CASE.contains(name)) {
            return arity == 0 || arity == 1 && LibrarySymbols.constantOwner(call.getArgument(0), "java.util.Locale");
        }
        if (name.equals("replace") && arity == 2) {
            return call.getArguments().stream().allMatch(argument ->
                    argument.isStringLiteralExpr() || argument.isCharLiteralExpr());
        }
        return SIMPLE.contains(name) && arity == 0;
    }

    public static TextTransform onString(Expression input, String label) {
        Expression value = Nodes.unwrap(input);
        return value instanceof MethodCallExpr call ? chain(call, label) : direct(value, label, false);
    }

    public static TextTransform chain(MethodCallExpr operation, String label) {
        Expression current = operation;
        boolean locale = false;
        for (int step = 0; step < 8 && current instanceof MethodCallExpr call; step++) {
            if (!stringOperation(call)) {
                return null;
            }
            locale |= CASE.contains(call.getNameAsString()) && call.getArguments().isEmpty();
            current = Nodes.unwrap(call.getScope().orElseThrow());
        }
        return direct(current, label, locale);
    }

    public static TextTransform direct(Expression expression, String label, boolean locale) {
        if (!expression.isNameExpr() && !(expression instanceof FieldAccessExpr field && field.getScope().isThisExpr())) {
            return null;
        }
        if (StringGrowth.text(expression) || LocalTypes.findDeclaration(expression).orElse(null) instanceof Parameter parameter
                && ElementTypes.of(parameter).filter(type -> LibraryTypes.compatible(type, "java.lang.String")).isPresent()) {
            return new TextTransform(expression, label, locale);
        }
        return null;
    }

    public Node stableInput() {
        Node root = LocalTypes.aliasRoot(input).orElse(null);
        if (root == null || ConstantValues.isReassigned(root)) {
            return null;
        }
        if (root instanceof VariableDeclarator variable && variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                && !field.isFinal()) {
            return null;
        }
        return root;
    }
}
