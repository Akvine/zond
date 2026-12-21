package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Алфавит источника или конечное множество имён, с которыми будет сопоставлен результат. */
public final class LocaleIndependentText {
    private static final Pattern NEUTRAL = Pattern.compile("[\\x00-\\x7f&&[^iI]]*");
    private static final Pattern HEX_PATTERN = Pattern.compile(
            "\\^?(?:\\[(?:0-9|a-f|A-F)+\\](?:\\{[0-9]+(?:,[0-9]*)?}|[+*?])?|-)+\\$?");
    private static final Set<String> HEX_METHODS = Set.of("toHexString", "encodeHexString", "formatHex", "toHex");
    private static final List<String> TIME_UNITS = Arrays.stream(TimeUnit.values()).map(Enum::name).toList();

    private LocaleIndependentText() {
    }

    public static boolean neutral(String text) {
        return NEUTRAL.matcher(text).matches();
    }

    public static boolean source(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof ArrayAccessExpr part) {
            return firstAddressBlock(part);
        }
        if (value.isStringLiteralExpr()) {
            return neutral(value.asStringLiteralExpr().asString());
        }
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        if (HEX_METHODS.contains(call.getNameAsString()) && !Types.isDeclaredInProject(call)) {
            return true;
        }
        if (cleanedUuid(call)) {
            return true;
        }
        return enumNames(call).filter(names -> !names.isEmpty() && names.stream().allMatch(LocaleIndependentText::neutral))
                .isPresent();
    }

    public static boolean acceptedNames(MethodCallExpr lookup) {
        if (!lookup.getNameAsString().equals("valueOf") || lookup.getArguments().size() != 1) {
            return false;
        }
        Optional<EnumDeclaration> owner;
        if (lookup.getScope().isEmpty()) {
            owner = lookup.findAncestor(EnumDeclaration.class);
        } else {
            Expression scope = lookup.getScope().get();
            if (LocalTypes.findDeclaration(scope).isPresent()) {
                return false;
            }
            owner = enumType(scope, Nodes.text(scope));
        }
        return owner.filter(type -> type.getMethodsByName("valueOf").isEmpty() && !type.getEntries().isEmpty())
                .filter(type -> type.getEntries().stream().allMatch(item -> neutral(item.getNameAsString()))).isPresent();
    }

    public static boolean hexMatch(MethodCallExpr matcher) {
        if (!matcher.getNameAsString().equals("matcher") || matcher.getArguments().size() != 1
                || matcher.getScope().isEmpty() || !(matcher.getParentNode().orElse(null) instanceof MethodCallExpr end)
                || end.getScope().orElse(null) != matcher || !end.getNameAsString().equals("matches")) {
            return false;
        }
        Expression scope = matcher.getScope().get();
        if (LocalTypes.findDeclaration(scope).orElse(null) instanceof VariableDeclarator variable
                && variable.getParentNode().filter(owner -> owner instanceof FieldDeclaration field
                && field.isFinal()).isPresent() && variable.getInitializer().isPresent()) {
            scope = variable.getInitializer().get();
        }
        return scope instanceof MethodCallExpr compile && compile.getNameAsString().equals("compile")
                && MethodCalls.isStaticCallOn(compile, "java.util.regex.Pattern") && compile.getArguments().size() == 1
                && compile.getArgument(0).isStringLiteralExpr()
                && HEX_PATTERN.matcher(compile.getArgument(0).asStringLiteralExpr().asString()).matches();
    }

    private static boolean cleanedUuid(MethodCallExpr call) {
        MethodCallExpr text = call;
        if (Set.of("replace", "replaceAll").contains(call.getNameAsString()) && call.getArguments().size() == 2
                && call.getArgument(0).isStringLiteralExpr() && call.getArgument(1).isStringLiteralExpr()
                && call.getArgument(0).asStringLiteralExpr().asString().equals("-")
                && neutral(call.getArgument(1).asStringLiteralExpr().asString())
                && call.getScope().orElse(null) instanceof MethodCallExpr original) {
            text = original;
        }
        if (!text.getNameAsString().equals("toString") || !text.getArguments().isEmpty() || text.getScope().isEmpty()) {
            return false;
        }
        Expression owner = text.getScope().get();
        return owner instanceof MethodCallExpr create && create.getNameAsString().equals("randomUUID")
                && MethodCalls.isStaticCallOn(create, "java.util.UUID")
                || LibraryTypes.isType(owner, "java.util.UUID");
    }

    private static Optional<List<String>> enumNames(MethodCallExpr call) {
        int length = Integer.MAX_VALUE;
        MethodCallExpr name = call;
        if (call.getNameAsString().equals("substring") && call.getArguments().size() == 2
                && call.getArgument(0).isIntegerLiteralExpr() && call.getArgument(0).toString().equals("0")
                && call.getArgument(1).isIntegerLiteralExpr() && call.getArgument(1).toString().equals("1")
                && call.getScope().orElse(null) instanceof MethodCallExpr parent) {
            length = 1;
            name = parent;
        }
        if (!name.getNameAsString().equals("name") || name.getScope().isEmpty() || !name.getArguments().isEmpty()) {
            return Optional.empty();
        }
        Expression code = name.getScope().get();
        int limit = length;
        if (LibraryTypes.isType(code, "java.util.concurrent.TimeUnit")) {
            return Optional.of(TIME_UNITS.stream().map(text -> text.substring(0, Math.min(text.length(), limit))).toList());
        }
        return LocalTypes.typeOf(code).flatMap(type -> enumType(code, type)).map(owner -> owner.getEntries().stream()
                .map(item -> item.getNameAsString()).map(text -> text.substring(0, Math.min(text.length(), limit))).toList());
    }

    private static Optional<EnumDeclaration> enumType(Expression use, String name) {
        return ProjectDeclarations.of(use).find(name, use).filter(EnumDeclaration.class::isInstance)
                .map(EnumDeclaration.class::cast);
    }

    private static boolean firstAddressBlock(ArrayAccessExpr part) {
        if (!part.getIndex().toString().equals("0") || !(part.getName() instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator variable)
                || Nodes.enclosingCallable(variable).isEmpty() || ConstantValues.isReassigned(variable)
                || !(variable.getInitializer().orElse(null) instanceof MethodCallExpr split)
                || !split.getNameAsString().equals("split") || split.getArguments().size() != 1
                || !split.getArgument(0).isStringLiteralExpr() || !split.getArgument(0).asStringLiteralExpr().asString().equals(":")
                || !(split.getScope().orElse(null) instanceof MethodCallExpr address)
                || !address.getNameAsString().equals("getHostAddress") || !address.getArguments().isEmpty()
                || !(address.getScope().orElse(null) instanceof MethodCallExpr parse)
                || !parse.getNameAsString().equals("forString")
                || !MethodCalls.isStaticCallOn(parse, "com.google.common.net.InetAddresses")) {
            return false;
        }
        return Nodes.enclosingCallable(name).filter(owner -> owner == Nodes.enclosingCallable(variable).orElse(null))
                .filter(owner -> owner.findAll(NameExpr.class).stream()
                        .filter(use -> use.getNameAsString().equals(name.getNameAsString()))
                        .allMatch(use -> use.getParentNode().orElse(null) == part)).isPresent();
    }
}
