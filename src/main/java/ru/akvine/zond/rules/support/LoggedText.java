package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Для журнала важны сохраняемые символы и реально использованные поля форматирования. */
public final class LoggedText {
    private static final Set<String> STRING_TRANSFORMS = Set.of("strip", "stripLeading", "stripTrailing", "trim",
            "toUpperCase", "toLowerCase", "substring", "subSequence", "repeat", "replace", "replaceAll");
    private static final Set<String> METADATA = Set.of("length", "hashCode", "isEmpty", "isBlank", "codePointCount",
            "codePointAt", "codePointBefore", "indexOf", "lastIndexOf", "matches", "startsWith", "endsWith", "contains");
    private static final Set<String> ENCODED = Set.of("getQueryString", "getRequestURI", "getRequestURL",
            "getHeader", "getHeaders");
    private static final int MAX_STEPS = 16;

    private LoggedText() {
    }

    /** Пустой Optional оставляет обработку общей модели потоков. Пустой список доказывает отсутствие источника. */
    public static Optional<List<Expression>> inputs(MethodCallExpr call) {
        Optional<List<LogBindings.Field>> formatted = FormattedValues.string(call);
        if (formatted.isPresent()) {
            return Optional.of(formatted.get().stream().map(LogBindings.Field::value).toList());
        }
        String method = call.getNameAsString();
        if (method.equals("encode") && call.getArguments().size() == 2
                && MethodCalls.isStaticCallOn(call, "java.net.URLEncoder")) {
            return Optional.of(List.of());
        }
        if (method.equals("encodeToString") && call.getScope().map(LocalTypes::initialExpression)
                .orElse(null) instanceof MethodCallExpr encoder && encoder.getArguments().isEmpty()
                && (encoder.getNameAsString().equals("getEncoder") || encoder.getNameAsString().equals("getUrlEncoder"))
                && MethodCalls.isStaticCallOn(encoder, "java.util.Base64")) {
            return Optional.of(List.of());
        }
        if (call.getScope().isEmpty()) {
            return Optional.empty();
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        if (singleLineStreamResult(call, scope)) {
            return Optional.of(call.getArguments());
        }
        if (METADATA.contains(method) && string(scope)) {
            return Optional.of(List.of());
        }
        if (!replacement(call) || !string(scope)) {
            return Optional.empty();
        }
        return Optional.of(singleLine(call) ? List.of() : List.of(scope, call.getArgument(1)));
    }

    public static boolean encodedRequestPart(MethodCallExpr call) {
        return ENCODED.contains(call.getNameAsString()) && call.getScope().isPresent();
    }

    public static boolean decodedRequest(MethodCallExpr call) {
        return call.getNameAsString().equals("decode") && !call.getArguments().isEmpty()
                && MethodCalls.isStaticCallOn(call, "java.net.URLDecoder")
                && LocalTypes.initialExpression(call.getArgument(0)) instanceof MethodCallExpr input
                && encodedRequestPart(input);
    }

    public static boolean singleLineStreamResult(MethodCallExpr call, Expression scope) {
        if (call.getNameAsString().equals("orElse") && call.getArguments().size() == 1
                && scope instanceof MethodCallExpr first && first.getArguments().isEmpty()
                && (first.getNameAsString().equals("findFirst") || first.getNameAsString().equals("findAny"))) {
            return first.getScope().filter(LoggedText::lines).isPresent();
        }
        return call.getNameAsString().equals("reduce") && call.getArguments().size() == 2 && lines(scope)
                && call.getArgument(1) instanceof MethodReferenceExpr reducer
                && reducer.getIdentifier().equals("concat") && reducer.getScope().toString().equals("String");
    }

    public static boolean lines(Expression scope) {
        return scope instanceof MethodCallExpr lines && lines.getNameAsString().equals("lines")
                && lines.getArguments().isEmpty() && lines.getScope().filter(LoggedText::string).isPresent();
    }

    /** При положительном limit в последней части остаётся вся необработанная строка. */
    public static boolean splitPart(ArrayAccessExpr access) {
        if (!(Nodes.unwrap(access.getName()) instanceof MethodCallExpr split)
                || !split.getNameAsString().equals("split") || split.getScope().filter(LoggedText::string).isEmpty()
                || split.getArguments().isEmpty() || split.getArguments().size() > 2
                || LogBindings.text(split.getArgument(0)).map(LineBreakPattern::removedBy).orElse(0) != LineBreakPattern.BOTH) {
            return false;
        }
        if (split.getArguments().size() == 1) {
            return true;
        }
        Long limit = ConstantOperations.number(split.getArgument(1));
        Long index = ConstantOperations.number(access.getIndex());
        return limit != null && (limit <= 0 || index != null && index >= 0 && index < limit - 1);
    }

    public static boolean replacement(MethodCallExpr call) {
        String name = call.getNameAsString();
        return call.getArguments().size() == 2 && (name.equals("replace") || name.equals("replaceAll"));
    }

    public static boolean string(Expression value) {
        Expression current = value;
        for (int step = 0; step < MAX_STEPS; step++) {
            if (current instanceof MethodCallExpr call && STRING_TRANSFORMS.contains(call.getNameAsString())
                    && call.getScope().isPresent()) {
                current = Nodes.unwrap(call.getScope().get());
            } else {
                return current.isStringLiteralExpr() || current.isTextBlockLiteralExpr()
                        || LocalTypes.typeOf(current).filter("String"::equals).isPresent()
                        || current instanceof MethodCallExpr read && read.getNameAsString().equals("getParameter")
                        && read.getScope().flatMap(LocalTypes::typeOf)
                        .filter(type -> type.equals("HttpServletRequest") || type.equals("ServletRequest")).isPresent();
            }
        }
        return false;
    }

    /** Идём от последнего преобразования. Сначала убеждаемся, что оно само не добавляет нужный разделитель. */
    public static boolean singleLine(MethodCallExpr expression) {
        int needed = LineBreakPattern.BOTH;
        Expression current = expression;
        for (int step = 0; step < MAX_STEPS; step++) {
            if (current instanceof NameExpr name) {
                current = assigned(name);
                continue;
            }
            if (!(current instanceof MethodCallExpr call) || call.getScope().isEmpty()
                    || !STRING_TRANSFORMS.contains(call.getNameAsString())) {
                return false;
            }
            if (replacement(call)) {
                boolean regex = call.getNameAsString().equals("replaceAll");
                String pattern = text(call.getArgument(0));
                String value = text(call.getArgument(1));
                if (pattern == null || value == null || regex && value.indexOf('$') >= 0
                        || (LineBreakPattern.present(value) & needed) != 0) {
                    return false;
                }
                int removed = regex ? LineBreakPattern.removedBy(pattern) : LineBreakPattern.literal(pattern);
                needed &= ~removed;
                if (needed == 0) {
                    return true;
                }
            }
            current = Nodes.unwrap(call.getScope().get());
        }
        return false;
    }

    public static Expression assigned(NameExpr use) {
        Node root = Nodes.enclosingCallable(use).orElse(null);
        if (root == null) {
            return null;
        }
        Set<Node> reaching = ReachingDefinitions.of(root).definitionsOf(use).orElse(Set.of());
        if (reaching.size() == 1) {
            Node definition = reaching.iterator().next();
            if (definition instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
                return Nodes.unwrap(assignment.getValue());
            }
            if (definition instanceof VariableDeclarator local) {
                return local.getInitializer().map(Nodes::unwrap).orElse(null);
            }
        }
        return null;
    }

    public static String text(Expression expression) {
        Expression value = LocalTypes.initialExpression(expression);
        if (value.isCharLiteralExpr()) {
            return String.valueOf(value.asCharLiteralExpr().asChar());
        }
        return LogBindings.text(value).orElse(null);
    }
}
