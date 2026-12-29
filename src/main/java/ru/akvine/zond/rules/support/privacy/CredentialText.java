package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.FallbackSelection;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalPresence;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static java.util.Optional.empty;
import static java.util.Optional.of;

/** Только операции с известным результатом. Код проекта и строки форматирования не исполняются. */
public final class CredentialText {
    private static final int MAX_DEPTH = 12;
    private static final int MAX_LENGTH = 16_384;
    private static final int MAX_PARTS = 128;
    private static final Set<String> STRING_DEFAULTS = Set.of("defaultIfEmpty", "defaultIfBlank", "defaultString");
    private int remaining = 128;
    private final OptionalPresence presence = new OptionalPresence();

    public record Constant(String text, boolean fallback) {
        public Constant(String text) {
            this(text, false);
        }

        public Constant alternative() {
            return new Constant(text, true);
        }

        @Override
        public String toString() {
            return "Constant[fallback=" + fallback + "]";
        }
    }

    public record Argument(Expression input, Scope scope) {
    }

    public static final class Scope {
        private final Map<Node, Argument> values = new IdentityHashMap<>();
        private final ArgumentFacts facts = new ArgumentFacts();

        public void bind(Parameter parameter, Expression input, Scope parent) {
            if (!ConstantValues.isReassigned(parameter)) {
                values.put(parameter, new Argument(input, parent));
                parent.facts.constant(input).ifPresent(value -> facts.bind(parameter, value));
            }
        }
    }

    public static Optional<Constant> ofExpression(Expression input) {
        return new CredentialText().resolve(input, new Scope(), 0);
    }

    public Optional<Constant> resolve(Expression input, Scope scope, int depth) {
        if (depth > MAX_DEPTH || remaining-- <= 0) {
            return empty();
        }
        Expression value = Nodes.unwrap(input);
        if (value.isStringLiteralExpr()) {
            return literal(value.asStringLiteralExpr().asString());
        }
        if (value.isTextBlockLiteralExpr()) {
            return literal(value.asTextBlockLiteralExpr().asString().strip());
        }
        if (value.isMethodCallExpr()) {
            return method(value.asMethodCallExpr(), scope, depth + 1);
        }
        if (value instanceof ObjectCreationExpr object && object.getArguments().size() == 1
                && object.getType().getNameAsString().equals("String") && DiagnosticMethods.owner(object).isEmpty()) {
            return resolve(object.getArgument(0), scope, depth + 1);
        }
        if (value.isArrayCreationExpr() && value.asArrayCreationExpr().getElementType().isPrimitiveType()) {
            return value.asArrayCreationExpr().getInitializer().flatMap(CredentialText::characters);
        }
        if (value instanceof ArrayInitializerExpr array) {
            return characters(array);
        }
        if (value.isConditionalExpr()) {
            return scope.facts.condition(value.asConditionalExpr().getCondition()).flatMap(condition -> resolve(
                    condition ? value.asConditionalExpr().getThenExpr() : value.asConditionalExpr().getElseExpr(),
                    scope, depth + 1));
        }
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            Argument argument = scope.values.get(LocalTypes.findDeclaration(value).orElse(null));
            if (argument != null) {
                return resolve(argument.input(), argument.scope(), depth + 1);
            }
            Optional<VariableDeclarator> variable = ConstantDeclarations.variable(value)
                    .filter(ConstantDeclarations::stable);
            if (variable.isPresent() && variable.get().getInitializer().isPresent() && !variable.get().getType().isArrayType()) {
                return resolve(variable.get().getInitializer().get(), scope, depth + 1);
            }
        }
        Optional<String> evaluated = ConstantValues.evaluate(value).filter(String.class::isInstance).map(String.class::cast);
        if (evaluated.isPresent()) {
            return literal(evaluated.get());
        }
        if (value.isBinaryExpr() && value.asBinaryExpr().getOperator()
                == com.github.javaparser.ast.expr.BinaryExpr.Operator.PLUS) {
            return concatenate(value.asBinaryExpr().getLeft(), value.asBinaryExpr().getRight(), scope, depth + 1);
        }
        return empty();
    }

    public static Optional<Constant> characters(ArrayInitializerExpr array) {
        if (array.getValues().size() > MAX_LENGTH) {
            return empty();
        }
        StringBuilder text = new StringBuilder();
        for (Expression item : array.getValues()) {
            if (!item.isCharLiteralExpr()) {
                return empty();
            }
            text.append(item.asCharLiteralExpr().asChar());
        }
        return literal(text.toString());
    }

    public static Optional<Constant> literal(String value) {
        return value.length() <= MAX_LENGTH ? of(new Constant(value)) : empty();
    }

    public Optional<Constant> concatenate(Expression left, Expression right, Scope scope, int depth) {
        Optional<Constant> first = resolve(left, scope, depth);
        if (first.isEmpty()) {
            return empty();
        }
        return resolve(right, scope, depth).flatMap(second -> {
            Constant start = first.get();
            if (start.text().length() + second.text().length() > MAX_LENGTH) {
                return empty();
            }
            return of(new Constant(start.text() + second.text(), start.fallback() || second.fallback()));
        });
    }

    public Optional<Constant> method(MethodCallExpr call, Scope scope, int depth) {
        String name = call.getNameAsString();
        List<Expression> args = call.getArguments();
        Expression receiver = call.getScope().orElse(null);
        if (args.size() > MAX_PARTS) {
            return empty();
        }
        if (receiver != null) {
            if (name.equals("toCharArray") && args.isEmpty() || name.equals("getBytes") && args.size() <= 1) {
                return resolve(receiver, scope, depth);
            }
            if (args.isEmpty() && (name.equals("trim") || name.equals("strip"))) {
                return resolve(receiver, scope, depth).map(item -> new Constant(
                        name.equals("trim") ? item.text().trim() : item.text().strip(), item.fallback()));
            }
            if (name.equals("concat") && args.size() == 1) {
                return concatenate(receiver, args.getFirst(), scope, depth);
            }
            if ((name.equals("valueOf") || name.equals("copyValueOf")) && args.size() == 1
                    && MethodCalls.isStaticCallOn(call, "java.lang.String")) {
                return resolve(args.getFirst(), scope, depth);
            }
            if (name.equals("join") && args.size() >= 2 && MethodCalls.isStaticCallOn(call, "java.lang.String")) {
                return join(args, scope, depth);
            }
            if (name.equals("formatted")) {
                return format(receiver, args, scope, depth);
            }
            if (name.equals("format") && !args.isEmpty() && MethodCalls.isStaticCallOn(call, "java.lang.String")) {
                return format(args.getFirst(), args.subList(1, args.size()), scope, depth);
            }
            Optional<FallbackSelection> selection = FallbackSelection.of(call, presence);
            if (selection.isPresent()) {
                FallbackSelection options = selection.get();
                if (options.primary() != null) {
                    Optional<Constant> first = resolve(options.primary(), scope, depth);
                    if (first.isPresent()) {
                        return first;
                    }
                }
                return options.alternative() == null ? empty()
                        : resolve(options.alternative(), scope, depth).map(Constant::alternative);
            }
            if (args.size() == 2 && STRING_DEFAULTS.contains(name)
                    && MethodCalls.isStaticCallOn(call, "org.apache.commons.lang3.StringUtils")) {
                Optional<Constant> first = resolve(args.getFirst(), scope, depth);
                if (first.isPresent() && !first.get().text().isEmpty()
                        && (!name.equals("defaultIfBlank") || !first.get().text().isBlank())) {
                    return first;
                }
                return resolve(args.getLast(), scope, depth).map(Constant::alternative);
            }
        }
        return declaration(call, scope, depth);
    }

    public Optional<Constant> declaration(MethodCallExpr call, Scope scope, int depth) {
        MethodDeclaration method = DiagnosticMethods.target(call).orElse(null);
        if (method == null || method.getParameters().size() != call.getArguments().size()
                || method.getParameters().stream().anyMatch(Parameter::isVarArgs)) {
            return empty();
        }
        Scope nested = new Scope();
        for (int i = 0; i < method.getParameters().size(); i++) {
            nested.bind(method.getParameter(i), call.getArgument(i), scope);
        }
        List<Expression> choices = DiagnosticMethods.returns(method);
        if (choices.size() > MAX_PARTS) {
            return empty();
        }
        for (Expression choice : choices) {
            if (nested.facts.reachable(choice, method)) {
                Optional<Constant> value = resolve(choice, nested, depth);
                if (value.isPresent()) {
                    return choices.size() > 1 ? value.map(Constant::alternative) : value;
                }
            }
        }
        return empty();
    }

    public Optional<Constant> join(List<Expression> args, Scope scope, int depth) {
        Optional<Constant> delimiter = resolve(args.getFirst(), scope, depth);
        if (delimiter.isEmpty()) {
            return empty();
        }
        boolean fallback = delimiter.get().fallback();
        StringBuilder text = new StringBuilder();
        for (int i = 1; i < args.size(); i++) {
            Optional<Constant> part = resolve(args.get(i), scope, depth);
            if (part.isEmpty()) {
                return empty();
            }
            fallback |= part.get().fallback();
            if (i > 1) {
                text.append(delimiter.get().text());
            }
            text.append(part.get().text());
            if (text.length() > MAX_LENGTH) {
                return empty();
            }
        }
        return of(new Constant(text.toString(), fallback));
    }

    /** Поддерживаются %s, %N$s и %%. Ширина, локаль и пользовательские преобразования не интерпретируются. */
    public Optional<Constant> format(Expression pattern, List<Expression> args, Scope scope, int depth) {
        Optional<Constant> template = resolve(pattern, scope, depth);
        if (template.isEmpty()) {
            return empty();
        }
        String text = template.get().text();
        boolean fallback = template.get().fallback();
        StringBuilder result = new StringBuilder();
        int sequential = 0;
        for (int i = 0; i < text.length(); i++) {
            if (result.length() > MAX_LENGTH) {
                return empty();
            }
            if (text.charAt(i) != '%') {
                result.append(text.charAt(i));
                continue;
            }
            if (++i == text.length()) {
                return empty();
            }
            if (text.charAt(i) == '%') {
                result.append('%');
                continue;
            }
            int position = 0;
            while (i < text.length() && text.charAt(i) >= '0' && text.charAt(i) <= '9') {
                position = position * 10 + text.charAt(i++) - '0';
                if (position > MAX_PARTS) {
                    return empty();
                }
            }
            if (position > 0 && (i >= text.length() || text.charAt(i++) != '$')) {
                return empty();
            }
            int index = position > 0 ? position - 1 : sequential++;
            if (i >= text.length() || text.charAt(i) != 's' || index >= args.size()) {
                return empty();
            }
            Optional<Constant> part = resolve(args.get(index), scope, depth);
            if (part.isEmpty()) {
                return empty();
            }
            fallback |= part.get().fallback();
            result.append(part.get().text());
        }
        return result.length() > MAX_LENGTH ? empty() : of(new Constant(result.toString(), fallback));
    }
}
