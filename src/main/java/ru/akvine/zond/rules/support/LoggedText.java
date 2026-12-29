package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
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
        Optional<List<Expression>> encoding = LogEncoding.inputs(call);
        if (encoding.isPresent()) {
            return encoding;
        }
        Optional<List<Expression>> json = LogJson.inputs(call);
        if (json.isPresent()) {
            return json;
        }
        Optional<List<Expression>> separated = SeparatedText.inputs(call);
        if (separated.isPresent()) {
            return separated;
        }
        Optional<List<Expression>> stream = LogStream.inputs(call);
        if (stream.isPresent() || call.getScope().isEmpty()) {
            return stream;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        if (method.equals("toString") && call.getArguments().isEmpty()
                && EncodingTransfers.buffer(scope, 0).kind() == EncodingTransfers.Kind.BYTE_BUFFER) {
            return Optional.of(List.of());
        }
        if (METADATA.contains(method) && string(scope)) {
            return Optional.of(List.of());
        }
        LogReplacement step = LogReplacement.of(call);
        if (step == null) {
            return Optional.empty();
        }
        return Optional.of(singleLine(call) ? List.of() : List.of(step.input(), step.replacement()));
    }

    public static boolean encodedRequestPart(MethodCallExpr call) {
        if (!ENCODED.contains(call.getNameAsString()) || call.getScope().isEmpty()) {
            return false;
        }
        return !projectAccessor(call);
    }

    /** Совпадение имени геттера DTO с методом ServletRequest ничего не говорит об источнике текста. */
    public static boolean projectAccessor(MethodCallExpr call) {
        String name = call.getNameAsString();
        int arity = call.getArguments().size();
        return call.getScope().flatMap(ConcreteReceiver::owner).filter(owner ->
                DeclaredMembers.of(owner).methods(name).stream()
                        .anyMatch(method -> ReturnContracts.accepts(method, arity))
                        || PersistenceAccessors.generated(owner, name, arity).isPresent()).isPresent();
    }

    public static boolean decodedRequest(MethodCallExpr call) {
        return call.getNameAsString().equals("decode") && !call.getArguments().isEmpty()
                && MethodCalls.isStaticCallOn(call, "java.net.URLDecoder")
                && LocalTypes.initialExpression(call.getArgument(0)) instanceof MethodCallExpr input
                && encodedRequestPart(input);
    }

    public static boolean replacement(MethodCallExpr call) {
        String name = call.getNameAsString();
        return call.getArguments().size() == 2 && (name.equals("replace") || name.equals("replaceAll"));
    }

    public static boolean string(Expression value) {
        Expression current = value;
        for (int step = 0; step < MAX_STEPS; step++) {
            if (current instanceof MethodCallExpr transform && LogReplacement.matcherReplacement(transform)
                    && LogReplacement.of(transform) != null) {
                return true;
            }
            if (current instanceof MethodCallExpr call && STRING_TRANSFORMS.contains(call.getNameAsString())
                    && call.getScope().isPresent()) {
                current = Nodes.unwrap(call.getScope().get());
            } else {
                return current.isStringLiteralExpr() || current.isTextBlockLiteralExpr()
                        || LocalTypes.typeOf(current).filter("String"::equals).isPresent()
                        || current instanceof NameExpr name && LogStream.stringParameter(name)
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
            if (!(current instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
                return false;
            }
            LogReplacement replacement = LogReplacement.of(call);
            if (replacement != null) {
                if ((replacement.added() & needed) != 0) {
                    return false;
                }
                needed &= ~replacement.removed();
                if (needed == 0) {
                    return true;
                }
                current = replacement.input();
            } else if (STRING_TRANSFORMS.contains(call.getNameAsString())) {
                current = Nodes.unwrap(call.getScope().get());
            } else {
                return false;
            }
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
