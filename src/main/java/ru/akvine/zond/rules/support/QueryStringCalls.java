package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.QueryFragments.EMPTY;
import static ru.akvine.zond.rules.support.QueryFragments.UNKNOWN;
import static ru.akvine.zond.rules.support.QueryFragments.UNREACHABLE;

/** Модель строковых операций. Форматы с произвольной шириной поля не исполняются. */
public final class QueryStringCalls {
    private static final Pattern PLACEHOLDER = Pattern.compile("%(?:(?:([1-9][0-9]{0,2})\\$)?([sd])|([%n]))");
    private final QueryVariants engine;
    private final Map<VariableDeclarator, JoinMode> joining = new IdentityHashMap<>();

    public record JoinMode(String separator, boolean countOnly) {}

    public QueryStringCalls(QueryVariants engine) {
        this.engine = engine;
    }

    public QueryFragments call(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return engine.helper(call);
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        String name = call.getNameAsString();
        List<Expression> args = call.getArguments();
        if (type(scope, "String") && !args.isEmpty()) {
            if (name.equals("format")) {
                int start = locale(args.getFirst()) ? 1 : 0;
                if (start < args.size()) {
                    return format(engine.evaluate(args.get(start)), args.subList(start + 1, args.size()));
                }
            }
            if (name.equals("join") && args.size() > 1) {
                return join(args.getFirst(), args.subList(1, args.size()));
            }
            if (name.equals("valueOf") && args.size() == 1) {
                return engine.evaluate(args.getFirst());
            }
        }
        if (args.isEmpty()) {
            switch (name) {
                case "toString" -> {
                    return asString(scope);
                }
                case "strip" -> {
                    return engine.evaluate(scope).transform(String::strip);
                }
                case "trim" -> {
                    return engine.evaluate(scope).transform(String::trim);
                }
                case "stripIndent" -> {
                    return engine.evaluate(scope).transform(String::stripIndent);
                }
                default -> { }
            }
        }
        if (name.equals("formatted")) {
            return format(engine.evaluate(scope), args);
        }
        if (args.size() == 1 && (name.equals("concat") || name.equals("append"))) {
            return engine.evaluate(scope).append(engine.evaluate(args.getFirst()));
        }
        if (args.size() == 1 && name.equals("add")) {
            return add(scope, args.getFirst());
        }
        if (args.size() == 2 && name.equals("insert") && Long.valueOf(0).equals(ConstantOperations.number(args.getFirst()))) {
            return engine.evaluate(args.getLast()).append(engine.evaluate(scope));
        }
        if (args.size() == 2 && name.equals("replace")) {
            return replace(engine.evaluate(scope), args.getFirst(), args.getLast());
        }
        return engine.helper(call);
    }

    public static boolean type(Expression expression, String name) {
        return expression.isNameExpr() && expression.asNameExpr().getNameAsString().equals(name)
                && LocalTypes.findDeclaration(expression).isEmpty()
                || expression.isFieldAccessExpr() && expression.asFieldAccessExpr().getNameAsString().equals(name)
                && expression.toString().startsWith("java.");
    }

    public static boolean locale(Expression expression) {
        return expression.isFieldAccessExpr() && type(expression.asFieldAccessExpr().getScope(), "Locale")
                || LocalTypes.typeOf(expression).filter("Locale"::equals).isPresent();
    }

    public QueryFragments replace(QueryFragments source, Expression target, Expression replacement) {
        Optional<String> key = QueryTexts.constant(target);
        Optional<String> value = QueryTexts.constant(replacement);
        if (key.isEmpty() || value.isEmpty() || key.get().isEmpty()) {
            return UNKNOWN;
        }
        return source.transform(text -> {
            long length = text.length();
            long growth = length / key.get().length() * Math.max(0, value.get().length() - key.get().length());
            return length + growth <= QueryFragments.MAX_LENGTH ? text.replace(key.get(), value.get()) : null;
        });
    }

    public Optional<ObjectCreationExpr> joiner(Expression scope) {
        Expression root = scope;
        while (root instanceof MethodCallExpr call && call.getNameAsString().equals("add")
                && call.getScope().isPresent()) {
            root = Nodes.unwrap(call.getScope().get());
        }
        if (root.isNameExpr() && LocalTypes.findDeclaration(root).orElse(null) instanceof VariableDeclarator local) {
            root = local.getInitializer().orElse(root);
        }
        return root.toObjectCreationExpr().filter(creation -> creation.getType().getNameAsString().equals("StringJoiner"));
    }

    public QueryFragments asString(Expression scope) {
        QueryFragments content = engine.evaluate(scope);
        Optional<ObjectCreationExpr> joiner = joiner(scope).filter(creation -> creation.getArguments().size() == 3);
        if (joiner.isEmpty()) {
            return content;
        }
        return engine.evaluate(joiner.get().getArgument(1)).append(content)
                .append(engine.evaluate(joiner.get().getArgument(2)));
    }

    public QueryFragments add(Expression scope, Expression addition) {
        Optional<JoinMode> mode = LocalTypes.findDeclaration(scope).map(joining::get);
        if (mode.filter(JoinMode::countOnly).isPresent()) {
            // Для args.toArray() важно только число добавлений, значения могут быть неизвестны.
            return engine.evaluate(scope).append(QueryFragments.text("?"));
        }
        Optional<String> delimiter = mode.map(JoinMode::separator)
                .or(() -> joiner(scope).filter(creation -> !creation.getArguments().isEmpty())
                        .flatMap(creation -> QueryTexts.constant(creation.getArgument(0))));
        if (delimiter.isEmpty()) {
            return UNKNOWN;
        }
        QueryFragments part = engine.evaluate(addition);
        // Пустой элемент отличается от отсутствующего. Не теряем эту разницу при вставке разделителя.
        if (part.symbolic() || part.texts().contains("")) {
            return UNKNOWN;
        }
        return engine.evaluate(scope).transform(text -> text.isEmpty() ? text : text + delimiter.get()).append(part);
    }

    /** Список допустим, только если все изменения до чтения сводятся к добавлениям в порядке обхода. */
    public Optional<QueryFragments> list(Expression value, String separator) {
        return list(value, separator, false);
    }

    public Optional<QueryFragments> list(Expression value, String separator, boolean countOnly) {
        if (!value.isNameExpr() || !(LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator local)
                || joining.containsKey(local) || ConstantValues.isReassigned(local)
                || !(local.getInitializer().orElse(null) instanceof ObjectCreationExpr init)
                || !init.getArguments().isEmpty() || init.getAnonymousClassBody().isPresent()) {
            return Optional.empty();
        }
        String type = init.getType().getNameAsString();
        if (!type.equals("ArrayList") && !type.equals("LinkedList")) {
            return Optional.empty();
        }
        joining.put(local, new JoinMode(separator, countOnly));
        try {
            return Optional.of(new QueryLocalFlow(engine).atUse(local, value, EMPTY, true));
        } finally {
            joining.remove(local);
        }
    }

    public Optional<QueryFragments> emptiness(Expression test, boolean expected) {
        if (!(test instanceof MethodCallExpr call) || !call.getNameAsString().equals("isEmpty")
                || !call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return Optional.empty();
        }
        return list(Nodes.unwrap(call.getScope().get()), " ").filter(QueryFragments::complete)
                .map(state -> state.pathsWithEmptyText(expected));
    }

    public QueryFragments join(Expression separator, List<Expression> values) {
        if (values.size() == 1) {
            Expression value = Nodes.unwrap(values.getFirst());
            Optional<QueryFragments> localList = QueryTexts.constant(separator).flatMap(text -> list(value, text));
            if (localList.isPresent()) {
                return localList.get();
            }
            if (value.isArrayCreationExpr() && value.asArrayCreationExpr().getInitializer().isPresent()) {
                values = value.asArrayCreationExpr().getInitializer().get().getValues();
            } else if (value instanceof MethodCallExpr factory && factory.getScope().isPresent()) {
                Expression owner = factory.getScope().get();
                if (type(owner, "List") && factory.getNameAsString().equals("of")
                        || type(owner, "Arrays") && factory.getNameAsString().equals("asList")) {
                    values = factory.getArguments();
                }
            }
        }
        QueryFragments delimiter = engine.evaluate(separator);
        QueryFragments result = EMPTY;
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                result = result.append(delimiter);
            }
            result = result.append(engine.evaluate(values.get(i)));
            if (!result.complete()) {
                return UNKNOWN;
            }
        }
        return result;
    }

    public QueryFragments format(QueryFragments templates, List<Expression> arguments) {
        if (!templates.complete() || templates.symbolic() || arguments.size() > 64) {
            return UNKNOWN;
        }
        List<QueryFragments> values = new ArrayList<>();
        for (Expression argument : arguments) {
            values.add(engine.evaluate(argument));
        }
        QueryFragments result = UNREACHABLE;
        for (QueryFragments.Variant template : templates.variants()) {
            QueryFragments prefix = EMPTY.under(template.positive(), true).under(template.negative(), false);
            result = result.union(substitute(prefix, template.text(), values));
        }
        return result;
    }

    public QueryFragments substitute(QueryFragments result, String template, List<QueryFragments> values) {
        Matcher matcher = PLACEHOLDER.matcher(template);
        int start = 0;
        int sequential = 0;
        int percent;
        while ((percent = template.indexOf('%', start)) >= 0) {
            if (!engine.step() || !matcher.region(percent, template.length()).lookingAt()) {
                return UNKNOWN;
            }
            result = result.append(QueryFragments.text(template.substring(start, percent)));
            if (matcher.group(3) != null) {
                result = result.append(QueryFragments.text(matcher.group(3).equals("%") ? "%" : "\n"));
            } else {
                int index = matcher.group(1) == null ? sequential++ : Integer.parseInt(matcher.group(1)) - 1;
                if (index >= values.size()) {
                    return UNKNOWN;
                }
                QueryFragments value = values.get(index);
                if (matcher.group(2).equals("d") && (value.symbolic()
                        || value.texts().stream().anyMatch(text -> !text.matches("-?[0-9]+")))) {
                    return UNKNOWN;
                }
                result = result.append(value);
            }
            if (!result.complete()) {
                return UNKNOWN;
            }
            start = matcher.end();
        }
        return result.append(QueryFragments.text(template.substring(start)));
    }
}
