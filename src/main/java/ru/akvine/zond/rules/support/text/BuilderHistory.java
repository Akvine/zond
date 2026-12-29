package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Индекс операций по экземпляру, включая псевдонимы, созданные вызовом append или add. */
public final class BuilderHistory {
    private static final Set<String> WRITES = Set.of("append", "appendCodePoint", "insert", "setLength", "setCharAt",
            "delete", "deleteCharAt", "replace", "reverse", "add", "merge", "setEmptyValue");
    private static final Set<String> TYPES = Set.of("StringBuilder", "StringBuffer", "StringJoiner");
    private static final int MAX_LINKS = 24;
    private static final int MAX_WRITES = 128;
    private static final DataKey<Map<Node, List<MethodCallExpr>>> BY_OBJECT = new DataKey<>() {
    };

    private BuilderHistory() {
    }

    public static boolean writes(MethodCallExpr method) {
        return WRITES.contains(method.getNameAsString());
    }

    public static boolean candidate(NameExpr name) {
        if (!(LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator local)) {
            return false;
        }
        if (local.getType().isVarType()) {
            return true;
        }
        if (local.getType().isClassOrInterfaceType()) {
            String type = local.getType().asClassOrInterfaceType().getNameAsString();
            return TYPES.contains(type) || type.equals("CharSequence") || type.equals("Object") || type.equals("Appendable");
        }
        return false;
    }

    public static ObjectCreationExpr origin(Expression input) {
        Expression current = Nodes.unwrap(input);
        LocalDefinitions definitions = null;
        for (int step = 0; step < MAX_LINKS; step++) {
            if (current instanceof NameExpr name && candidate(name)) {
                if (definitions == null) {
                    definitions = new LocalDefinitions(input);
                }
                Expression value = definitions.source(name);
                if (value == name) {
                    break;
                }
                current = value;
            } else if (current instanceof MethodCallExpr call && writes(call) && call.getScope().isPresent()) {
                current = Nodes.unwrap(call.getScope().get());
            } else if (current.isCastExpr()) {
                current = Nodes.unwrap(current.asCastExpr().getExpression());
            } else if (current instanceof ObjectCreationExpr object) {
                String type = object.getType().getNameAsString();
                if (TYPES.contains(type)) {
                    String prefix = type.equals("StringJoiner") ? "java.util." : "java.lang.";
                    return LibraryTypes.compatible(object.getType(), prefix + type) ? object : null;
                }
                break;
            } else {
                break;
            }
        }
        return null;
    }

    /** null означает, что порядок наблюдения неизвестен. Пустая история означает отсутствие записей. */
    public static List<MethodCallExpr> before(ObjectCreationExpr creation, Expression observation) {
        Node owner = Nodes.enclosingCallable(creation).orElse(null);
        if (owner == null || Nodes.enclosingCallable(observation).orElse(null) != owner
                || observation.getBegin().isEmpty() || Nodes.isInNestedScope(observation, owner)) {
            return null;
        }
        List<MethodCallExpr> events = index(owner).getOrDefault(creation, List.of());
        if (events.size() > MAX_WRITES) {
            return null;
        }
        List<MethodCallExpr> result = new ArrayList<>();
        Node loop = Nodes.enclosingLoop(observation).orElse(null);
        for (MethodCallExpr event : events) {
            if (event == observation || event.getEnd().orElseThrow().isBefore(observation.getBegin().get())
                    || Nodes.isInside(event, observation)) {
                if (!Branches.areExclusive(event, observation)) {
                    result.add(event);
                }
            } else if (loop != null && !Nodes.isInside(creation, loop) && Nodes.isInside(event, loop)) {
                // На следующей итерации эта запись может дойти до того же чтения.
                return null;
            }
        }
        return result;
    }

    public static Map<Node, List<MethodCallExpr>> index(Node owner) {
        synchronized (owner) {
            if (owner.containsData(BY_OBJECT)) {
                return owner.getData(BY_OBJECT);
            }
            Map<Node, List<MethodCallExpr>> writes = new IdentityHashMap<>();
            for (MethodCallExpr call : owner.findAll(MethodCallExpr.class, BuilderHistory::writes)) {
                if (call.getScope().isEmpty() || call.getEnd().isEmpty() || Nodes.isInNestedScope(call, owner)) {
                    continue;
                }
                ObjectCreationExpr creation = origin(call.getScope().get());
                if (creation != null && !ConstantValues.isUnreachable(call, owner)) {
                    writes.computeIfAbsent(creation, ignored -> new ArrayList<>()).add(call);
                }
            }
            // В цепочке receiver.append(a).append(b) внутренняя операция заканчивается первой.
            writes.values().forEach(list -> list.sort(Comparator.comparing(call -> call.getEnd().orElseThrow())));
            owner.setData(BY_OBJECT, writes);
            return writes;
        }
    }
}
