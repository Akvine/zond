package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.text.StringElements;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Ограниченная модель содержимого созданного в методе объекта. null означает неизвестную ячейку. */
public final class ContainerCells {
    private static final int MAX_SIZE = 128;
    private static final Set<String> LISTS = Set.of("ArrayList", "LinkedList", "Vector", "CopyOnWriteArrayList");
    private static final Set<String> MAPS = Set.of("HashMap", "LinkedHashMap", "ConcurrentHashMap", "Hashtable");
    private final List<Expression> sequence = new ArrayList<>();
    private final Map<String, Expression> entries = new HashMap<>();
    private final Kind kind;

    public enum Kind {
        ARRAY, LIST, MAP, REFERENCE
    }

    public ContainerCells(Kind kind) {
        this.kind = kind;
    }

    public static ContainerCells initial(Expression input) {
        Expression source = Nodes.unwrap(input);
        if (source.isArrayCreationExpr() || source.isArrayInitializerExpr()) {
            List<Expression> values = LocalArraySnapshot.initialContents(source, source.isArrayInitializerExpr()
                    ? source.asArrayInitializerExpr() : source.asArrayCreationExpr().getInitializer().orElse(null));
            return from(Kind.ARRAY, values);
        }
        if (!(source instanceof ObjectCreationExpr creation) || creation.getAnonymousClassBody().isPresent()) {
            return null;
        }
        List<Expression> args = creation.getArguments();
        if (LibraryTypes.matches(creation, MAPS) && args.isEmpty()) {
            return new ContainerCells(Kind.MAP);
        }
        if (LibraryTypes.isType(creation, "java.util.concurrent.atomic.AtomicReference") && args.size() <= 1) {
            return from(Kind.REFERENCE, args.isEmpty() ? Collections.singletonList(null) : args);
        }
        if (!LibraryTypes.matches(creation, LISTS)) {
            return null;
        }
        if (args.isEmpty() || args.size() == 1 && args.getFirst().isIntegerLiteralExpr()) {
            return new ContainerCells(Kind.LIST);
        }
        return args.size() == 1 ? from(Kind.LIST, list(args.getFirst())) : null;
    }

    public static List<Expression> list(Expression value) {
        return LocalTypes.initialExpression(value) instanceof MethodCallExpr call ? StringElements.list(call) : null;
    }

    public static ContainerCells from(Kind kind, List<Expression> values) {
        if (values == null || values.size() > MAX_SIZE) {
            return null;
        }
        ContainerCells cells = new ContainerCells(kind);
        cells.sequence.addAll(values);
        return cells;
    }

    public Expression at(int index) {
        return StringElements.select(sequence, index);
    }

    public int size() {
        return sequence.size();
    }

    public Expression selected(Expression key, ArgumentFacts facts) {
        if (kind == Kind.MAP) {
            return key == null ? null : entries.get(key(key, facts));
        }
        int index = kind == Kind.REFERENCE ? 0 : key == null ? -1 : StringElements.index(key, facts);
        return StringElements.select(sequence, index);
    }

    public boolean replace(int index, Expression value) {
        if (index < 0 || index >= sequence.size()) {
            return false;
        }
        sequence.set(index, value);
        return true;
    }

    public boolean apply(String method, List<Expression> args, ArgumentFacts facts) {
        if (method.equals("clear") && args.isEmpty()) {
            entries.clear();
            sequence.clear();
            return true;
        }
        if (kind == Kind.MAP) {
            return updateMap(method, args, facts);
        }
        if (kind == Kind.REFERENCE) {
            return (method.equals("set") || method.equals("lazySet") || method.equals("getAndSet"))
                    && args.size() == 1 && replace(0, args.getFirst());
        }
        if (method.equals("set") && args.size() == 2) {
            return replace(StringElements.index(args.getFirst(), facts), args.getLast());
        }
        if (kind == Kind.LIST && method.equals("remove") && args.size() == 1
                && LocalTypes.typeOf(args.getFirst()).filter("int"::equals).isPresent()) {
            int index = StringElements.index(args.getFirst(), facts);
            if (index < 0 || index >= size()) {
                return false;
            }
            sequence.remove(index);
            return true;
        }
        if (kind == Kind.LIST && (method.equals("add") || method.equals("addFirst") || method.equals("addLast"))
                && !args.isEmpty() && args.size() <= 2 && size() < MAX_SIZE) {
            int index = args.size() == 2 ? StringElements.index(args.getFirst(), facts) : method.equals("addFirst") ? 0 : size();
            if (index < 0 || index > size()) {
                return false;
            }
            sequence.add(index, args.getLast());
            return true;
        }
        if (method.equals("replaceAll") && args.size() == 1) {
            for (int i = 0; i < size(); i++) {
                sequence.set(i, projection(args.getFirst(), sequence.get(i), null, 1));
            }
            return true;
        }
        return false;
    }

    public static String key(Expression expression, ArgumentFacts facts) {
        Expression value = LocalTypes.initialExpression(expression);
        for (int step = 0; step < 8 && value.isConditionalExpr(); step++) {
            Expression test = Nodes.unwrap(value.asConditionalExpr().getCondition());
            Boolean condition = facts.condition(test).orElse(null);
            if (condition == null && test instanceof MethodCallExpr call) {
                condition = facts.predicate(call).orElse(null);
            }
            if (condition == null) {
                return null;
            }
            value = Nodes.unwrap(condition ? value.asConditionalExpr().getThenExpr() : value.asConditionalExpr().getElseExpr());
        }
        return facts.text(value);
    }

    public boolean updateMap(String method, List<Expression> args, ArgumentFacts facts) {
        if (args.isEmpty() || entries.size() >= MAX_SIZE) {
            return false;
        }
        if (method.equals("putAll") && args.size() == 1
                && LocalTypes.initialExpression(args.getFirst()) instanceof MethodCallExpr map
                && map.getNameAsString().equals("of") && LibrarySymbols.on(map, "java.util.Map")
                && map.getArguments().size() % 2 == 0) {
            for (int i = 0; i < map.getArguments().size(); i += 2) {
                if (!updateMap("put", List.of(map.getArgument(i), map.getArgument(i + 1)), facts)) {
                    return false;
                }
            }
            return true;
        }
        String key = key(args.getFirst(), facts);
        if (key == null) {
            return false;
        }
        Expression current = entries.get(key);
        if (method.equals("remove") && args.size() == 1) {
            entries.remove(key);
            return true;
        }
        if (method.equals("merge") && args.size() == 3 && current != null) {
            entries.put(key, projection(args.getLast(), current, args.get(1), 2));
            return true;
        }
        if (args.size() != 2) {
            return false;
        }
        Expression value = args.getLast();
        switch (method) {
            case "put" -> entries.put(key, value);
            case "replace" -> entries.replace(key, value);
            case "compute" -> entries.put(key, computed(key, args.getFirst(), current, value));
            case "computeIfPresent" -> {
                if (current == null || !OptionalPresence.notNull(current) && !optionalFactory(current)) {
                    return false;
                }
                entries.put(key, computed(key, args.getFirst(), current, value));
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    public boolean replaceEntries(Expression value) {
        if (kind != Kind.MAP || value == null) {
            return false;
        }
        entries.replaceAll((key, prior) -> value);
        return true;
    }

    public static Expression computed(String key, Expression keyExpression, Expression current, Expression value) {
        if (LocalTypes.initialExpression(value) instanceof LambdaExpr lambda && lambda.getParameters().size() == 2) {
            Expression result = OptionalTransform.result(lambda);
            if (result != null && result.isConditionalExpr()) {
                ArgumentFacts known = new ArgumentFacts();
                known.bind(lambda.getParameter(0), key);
                Boolean predicate = known.condition(result.asConditionalExpr().getCondition()).orElse(null);
                if (predicate != null) {
                    Expression selected = predicate ? result.asConditionalExpr().getThenExpr()
                            : result.asConditionalExpr().getElseExpr();
                    return substitute(lambda, Nodes.unwrap(selected), keyExpression, current);
                }
            }
        }
        return projection(value, keyExpression, current, 2);
    }

    public static boolean optionalFactory(Expression value) {
        return value instanceof MethodCallExpr call && LibrarySymbols.on(call, "java.util.Optional")
                && Set.of("of", "empty", "ofNullable").contains(call.getNameAsString());
    }

    public static Expression projection(Expression input, Expression first, Expression second, int arity) {
        Expression value = LocalTypes.initialExpression(input);
        if (!(value instanceof LambdaExpr lambda) || lambda.getParameters().size() != arity) {
            return null;
        }
        Expression result = OptionalTransform.result(lambda);
        if (result == null) {
            return null;
        }
        return substitute(lambda, result, first, second);
    }

    public static Expression substitute(LambdaExpr lambda, Expression result, Expression first, Expression second) {
        for (Parameter parameter : lambda.getParameters()) {
            if (LocalTypes.findDeclaration(result).orElse(null) == parameter) {
                return parameter == lambda.getParameter(0) ? first : second;
            }
            if (result.findFirst(NameExpr.class,
                    name -> LocalTypes.findDeclaration(name).orElse(null) == parameter).isPresent()) {
                return null;
            }
        }
        return result;
    }

    public boolean bulk(String method, List<Expression> args, ArgumentFacts facts) {
        if (method.equals("fill") && args.size() == 2) {
            Collections.fill(sequence, args.getLast());
            return true;
        }
        if (method.equals("reverse") && args.size() == 1) {
            Collections.reverse(sequence);
            return true;
        }
        if (method.equals("copy") && args.size() == 2) {
            List<Expression> source = list(args.getLast());
            if (source == null || source.size() > size()) {
                return false;
            }
            Collections.copy(sequence, source);
            return true;
        }
        if (method.equals("swap") && args.size() == 3) {
            int left = StringElements.index(args.get(1), facts);
            int right = StringElements.index(args.get(2), facts);
            if (left < 0 || left >= size() || right < 0 || right >= size()) {
                return false;
            }
            Collections.swap(sequence, left, right);
            return true;
        }
        return false;
    }
}
