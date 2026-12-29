package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** SimpleEntry разрешает null при создании. Запрет возникает только при копировании в неизменяемую карту. */
public final class MapEntryContents {
    private static final String KEY = "<entry.key>";
    private static final String VALUE = "<entry.value>";

    private MapEntryContents() {
    }

    public static boolean supported(ObjectCreationExpr creation) {
        String name = creation.getType().getNameAsString();
        if (!(name.equals("SimpleEntry") || name.equals("SimpleImmutableEntry"))
                || creation.getArguments().size() != 2 || creation.getAnonymousClassBody().isPresent()) {
            return false;
        }
        String written = creation.getType().getNameWithScope();
        String owner = "java.util.AbstractMap";
        if (written.equals("AbstractMap." + name)) {
            return LibraryTypes.imported(creation, owner, "AbstractMap");
        }
        return LibraryTypes.isType(creation.getType(), owner + "." + name);
    }

    public static Map<String, FlowValue> fields(List<FlowValue> inputs) {
        return Map.of(KEY, inputs.getFirst(), VALUE, inputs.getLast());
    }

    public static List<FlowValue> inputs(MethodCallExpr call, List<FlowValue> entries, FlowState state,
                                         ExpressionValues<Expression, Map<String, FlowValue>> constructed) {
        if (!call.getNameAsString().equals("ofEntries") || !LibrarySymbols.on(call, "java.util.Map")) {
            return entries;
        }
        List<FlowValue> result = new ArrayList<>(entries);
        for (Expression argument : call.getArguments()) {
            Expression value = ArrayContents.original(argument);
            if (value instanceof ArrayCreationExpr array && array.getInitializer().isPresent()) {
                for (Expression item : array.getInitializer().orElseThrow().getValues()) {
                    append(result, ArrayContents.original(item), state, constructed);
                }
            } else {
                append(result, value, state, constructed);
            }
        }
        return result;
    }

    public static void append(List<FlowValue> result, Expression value, FlowState state,
                              ExpressionValues<Expression, Map<String, FlowValue>> constructed) {
        String name = FlowInterpreter.key(value, state);
        if (name != null) {
            FlowValue key = state.heap.property(name, KEY);
            FlowValue item = state.heap.property(name, VALUE);
            if (key != null) {
                result.add(key);
            }
            if (item != null) {
                result.add(item);
            }
        } else if (value instanceof ObjectCreationExpr) {
            Map<String, FlowValue> fields = constructed.get(value);
            if (fields != null && fields.containsKey(KEY)) {
                result.add(fields.get(KEY));
                result.add(fields.get(VALUE));
            }
        }
    }
}
