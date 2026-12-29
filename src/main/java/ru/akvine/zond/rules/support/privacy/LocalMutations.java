package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loggers;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Записи в конкретный локальный объект и его устойчивые псевдонимы. Индекс создаётся один раз на метод. */
public final class LocalMutations {
    public record Write(Expression site, String operation, Expression key, Expression value) {
        public boolean conditional(Node before) {
            return Branches.isConditionalBefore(site, before);
        }

        public boolean escapes() {
            return operation.equals("escape");
        }
    }

    private static final Set<String> MUTATORS = Set.of("append", "insert", "setLength", "add", "addAll", "clear",
            "put", "putIfAbsent", "putAll", "set", "remove", "delete", "replace", "setProperty", "addFirst",
            "addLast", "offer", "push");
    private static final int MAX_LINKS = 32;
    private final Map<Node, Map<Node, List<Write>>> methods = new IdentityHashMap<>();

    public List<Write> before(Expression receiver, Node site) {
        if (!receiver.isNameExpr() || site.getBegin().isEmpty()) {
            return List.of();
        }
        Node declaration = LocalTypes.aliasRoot(receiver).orElse(null);
        if (!(declaration instanceof VariableDeclarator local) || ConstantValues.isReassigned(local)) {
            return List.of();
        }
        Node owner = Nodes.enclosingCallable(declaration).orElse(null);
        if (owner == null || Nodes.enclosingCallable(site).orElse(null) != owner) {
            return List.of();
        }
        List<Write> writes = methods.computeIfAbsent(owner, LocalMutations::index).get(declaration);
        if (writes == null) {
            return List.of();
        }
        List<Write> result = new ArrayList<>();
        for (Write write : writes) {
            if (!write.site().getEnd().orElseThrow().isBefore(site.getBegin().get())) {
                break;
            }
            if (!Branches.areExclusive(write.site(), site)) {
                result.add(write);
            }
        }
        return result;
    }

    public static Map<Node, List<Write>> index(Node owner) {
        Map<Node, List<Write>> result = new IdentityHashMap<>();
        for (MethodCallExpr method : owner.findAll(MethodCallExpr.class)) {
            String name = method.getNameAsString();
            boolean readOnly = pureRead(name) || Loggers.isLogCall(method);
            if (!readOnly) {
                arguments(result, owner, method, method.getArguments());
            }
            if ((!MUTATORS.contains(name) && !setter(name)) || method.getScope().isEmpty()) {
                if (!readOnly && method.getScope().isPresent()) {
                    remember(result, owner, method.getScope().get(), new Write(method, "escape", null, null));
                }
                continue;
            }
            List<Expression> args = method.getArguments();
            Expression key = args.size() > 1 ? args.getFirst() : null;
            Expression value = args.isEmpty() ? null : args.getLast();
            remember(result, owner, method.getScope().get(), new Write(method, name, key, value));
        }
        for (ObjectCreationExpr creation : owner.findAll(ObjectCreationExpr.class)) {
            arguments(result, owner, creation, creation.getArguments());
        }
        for (AssignExpr assign : owner.findAll(AssignExpr.class)) {
            Expression target = Nodes.unwrap(assign.getTarget());
            if (target instanceof ArrayAccessExpr array) {
                remember(result, owner, array.getName(), new Write(assign, "set", array.getIndex(), assign.getValue()));
            } else if (target instanceof FieldAccessExpr field) {
                remember(result, owner, field.getScope(), new Write(assign, "." + field.getNameAsString(),
                        null, assign.getValue()));
            }
        }
        result.values().forEach(list -> list.sort(Comparator.comparing(write -> write.site().getEnd().orElseThrow())));
        return result;
    }

    public static boolean pureRead(String name) {
        return name.startsWith("get") || DiagnosticMethods.metric(name) || name.equals("toString")
                || name.equals("writeValueAsString") || name.equals("toJson");
    }

    public static void arguments(Map<Node, List<Write>> result, Node owner, Expression invocation,
                                 List<Expression> args) {
        for (Expression arg : args) {
            if (Nodes.unwrap(arg).isNameExpr()) {
                remember(result, owner, arg, new Write(invocation, "escape", null, null));
            }
        }
    }

    public static boolean setter(String name) {
        return name.startsWith("set") && name.length() > 3 && Character.isUpperCase(name.charAt(3));
    }

    public static void remember(Map<Node, List<Write>> result, Node owner, Expression receiver, Write write) {
        Expression current = Nodes.unwrap(receiver);
        for (int i = 0; i < MAX_LINKS && current instanceof MethodCallExpr call; i++) {
            if (call.getScope().isEmpty() || !call.getNameAsString().equals("append") && !setter(call.getNameAsString())) {
                return;
            }
            current = Nodes.unwrap(call.getScope().get());
        }
        if (!(current instanceof NameExpr) || write.site().getEnd().isEmpty()
                || Nodes.isInNestedScope(write.site(), owner) || ConstantValues.isUnreachable(write.site(), owner)) {
            return;
        }
        Node root = LocalTypes.aliasRoot(current).orElse(null);
        if (root instanceof VariableDeclarator && Nodes.enclosingCallable(root).orElse(null) == owner) {
            result.computeIfAbsent(root, unused -> new ArrayList<>()).add(write);
        }
    }
}
