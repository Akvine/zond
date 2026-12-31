package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Точки компиляции шаблона в стандартной библиотеке. Аргумент Pattern.split уже является входным текстом. */
public final class RegexCalls {
    private static final String PATTERN = "java.util.regex.Pattern";
    private static final Set<String> STRING_METHODS = Set.of("matches", "replaceAll", "replaceFirst", "split", "splitWithDelimiters");
    private static final Pattern REGEX_SYNTAX = Pattern.compile("[\\\\\\[\\](){}.*+?^$|]");
    private static final String SPLIT_SPECIAL = ".$|()[{^?*+\\";
    private static final Set<String> COMPILED = Set.of("matcher", "compile", "createMatcher", "onPattern", "on");

    private RegexCalls() {
    }

    public static boolean candidate(MethodCallExpr call) {
        int arity = call.getArguments().size();
        if (arity == 0 || arity > 2) {
            return false;
        }
        String method = call.getNameAsString();
        if (method.equals("compile") || method.equals("matches") && arity == 2) {
            return LibrarySymbols.on(call, PATTERN);
        }
        if (!STRING_METHODS.contains(method) || call.getScope().isEmpty()
                || arity == 1 && !method.equals("matches") && !method.equals("split")) {
            return false;
        }
        return stringReceiver(call);
    }

    /** Неполные фрагменты допускают неявный параметр лямбды. Известный тип другой библиотеки имеет приоритет. */
    public static boolean stringReceiver(MethodCallExpr call) {
        Expression receiver = Nodes.unwrap(call.getScope().orElseThrow());
        if (receiver.isThisExpr() || receiver.isSuperExpr() || Types.isDeclaredInProject(call)) {
            return false;
        }
        Optional<String> type = LocalTypes.typeOf(receiver);
        if (type.isPresent() && !type.get().isBlank()) {
            return type.get().equals("String") && LibraryTypes.compatible(receiver, "String", "java.lang.String");
        }
        if (receiver instanceof MethodCallExpr source) {
            if (COMPILED.contains(source.getNameAsString())) {
                return false;
            }
            if ((source.getScope().isEmpty() || source.getScope().get().isThisExpr())
                    && Nodes.enclosingCallable(source).flatMap(Node::getParentNode).orElse(null) instanceof TypeDeclaration<?> owner) {
                MethodDeclaration method = MethodCalls.findCallee(source, owner).orElse(null);
                if (method != null) {
                    return LibraryTypes.compatible(method.getType(), "java.lang.String");
                }
            }
        }
        return !receiver.isNameExpr() || LocalTypes.findDeclaration(receiver).isPresent()
                || !Character.isUpperCase(receiver.asNameExpr().getNameAsString().charAt(0));
    }

    public static boolean compileReference(MethodReferenceExpr reference) {
        if (!reference.getIdentifier().equals("compile") || !MethodReferences.receiverName(reference).isEmpty()) {
            return false;
        }
        String receiver = reference.getScope().toString();
        return receiver.equals(PATTERN) || receiver.equals("Pattern") && LibraryTypes.imported(reference, PATTERN, "Pattern");
    }

    public static boolean splitting(MethodCallExpr call) {
        return Evidence.named(call, "split", "splitWithDelimiters");
    }

    public static Optional<String> text(Expression expression) {
        return ConstantValues.evaluate(expression).filter(String.class::isInstance).map(String.class::cast);
    }

    public static boolean replacesPlainText(MethodCallExpr call) {
        if (!call.getNameAsString().equals("replaceAll") || call.getArguments().size() != 2) {
            return false;
        }
        return text(call.getArgument(0)).filter(value -> !REGEX_SYNTAX.matcher(value).find()).isPresent()
                && text(call.getArgument(1)).filter(value -> !value.contains("$") && !value.contains("\\")).isPresent();
    }

    /** Одиночный разделитель и экранированный знак, кроме суррогатных пар, String разбирает самостоятельно. */
    public static boolean splitsWithoutRegex(String regex) {
        if (regex.length() == 1) {
            return !Character.isSurrogate(regex.charAt(0)) && SPLIT_SPECIAL.indexOf(regex.charAt(0)) < 0;
        }
        if (regex.length() != 2 || regex.charAt(0) != '\\') {
            return false;
        }
        char symbol = regex.charAt(1);
        boolean asciiAlphanumeric = symbol >= '0' && symbol <= '9' || symbol >= 'a' && symbol <= 'z'
                || symbol >= 'A' && symbol <= 'Z';
        return !asciiAlphanumeric && !Character.isSurrogate(symbol);
    }
}
