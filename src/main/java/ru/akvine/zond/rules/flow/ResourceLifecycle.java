package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import ru.akvine.zond.rules.flow.HeapState.Ref;

/** Закрытие относится к объекту. Переименование или переназначение ссылки его не отменяет. */
public record ResourceLifecycle(Map<Ref, Closure> closed) {
    public static final ResourceLifecycle EMPTY = new ResourceLifecycle(Map.of());

    public record Closure(Node origin, boolean reported) {}

    private static final Set<String> NO_OP_CLOSE = Set.of(
            "ByteArrayInputStream", "ByteArrayOutputStream", "CharArrayWriter", "StringWriter");
    private static final Pattern IO_OPERATION = Pattern.compile(
            "(read|write|print|send|execute|prepare|query|fetch|load|save|persist|insert|delete|commit|rollback"
                    + "|flush|transfer|skip|seek|receive|accept|poll|submit|publish|create|next|append|put|mark"
                    + "|available|lock|begin|merge|update|find|scan|upload|download|getInputStream|getOutputStream"
                    + "|getResultSet|getConnection|getMetaData|getReader|getWriter|getChannel).*");
    private static final Pattern ROW_GETTER = Pattern.compile(
            "get(Int|Long|Short|Byte|String|Bytes|Object|Double|Float|Boolean|Date|Time|Timestamp|BigDecimal)");

    public ResourceLifecycle {
        closed = Map.copyOf(closed);
    }

    public static boolean requiresOpen(MethodCallExpr call) {
        String method = call.getNameAsString();
        return IO_OPERATION.matcher(method).matches()
                || !call.getArguments().isEmpty() && ROW_GETTER.matcher(method).matches();
    }

    public static boolean reopened(String method) {
        return method.equals("open") || method.equals("reopen") || method.equals("connect");
    }

    public ResourceLifecycle close(Set<Ref> targets, String declaredType, Node origin) {
        if (targets.size() != 1 || closed.size() >= HeapState.MAX_PROPERTIES) {
            return this;
        }
        Ref resource = targets.iterator().next();
        String type = resource.type == null ? declaredType : resource.type;
        if (type != null && NO_OP_CLOSE.contains(type) || closed.containsKey(resource)) {
            return this;
        }
        Map<Ref, Closure> next = new HashMap<>(closed);
        next.put(resource, new Closure(origin, false));
        return new ResourceLifecycle(next);
    }

    public ResourceLifecycle reopen(Set<Ref> targets) {
        if (targets.stream().noneMatch(closed::containsKey)) {
            return this;
        }
        Map<Ref, Closure> next = new HashMap<>(closed);
        next.keySet().removeAll(targets);
        return new ResourceLifecycle(next);
    }

    public Closure violation(Set<Ref> targets) {
        Closure result = null;
        for (Ref target : targets) {
            Closure current = closed.get(target);
            if (current == null || current.reported) {
                return null;
            }
            result = result == null ? current : merge(result, current);
        }
        return result;
    }

    public ResourceLifecycle reported(Ref target) {
        Map<Ref, Closure> next = new HashMap<>(closed);
        next.put(target, new Closure(closed.get(target).origin, true));
        return new ResourceLifecycle(next);
    }

    public ResourceLifecycle substitute(Ref old, Ref replacement) {
        if (!closed.containsKey(old)) {
            return this;
        }
        Map<Ref, Closure> next = new HashMap<>(closed);
        next.merge(replacement, next.remove(old), ResourceLifecycle::merge);
        return new ResourceLifecycle(next);
    }

    public static Closure merge(Closure left, Closure right) {
        Node origin = left.origin == right.origin ? left.origin : null;
        return new Closure(origin, left.reported || right.reported);
    }

    // Достоверная ошибка требует закрытия на всех путях, доходящих до операции.
    public ResourceLifecycle join(ResourceLifecycle other) {
        if (this == other) {
            return this;
        }
        if (closed.isEmpty() || other.closed.isEmpty()) {
            return EMPTY;
        }
        Map<Ref, Closure> common = new HashMap<>();
        closed.forEach((target, event) -> {
            Closure second = other.closed.get(target);
            if (second != null) {
                common.put(target, merge(event, second));
            }
        });
        return common.isEmpty() ? EMPTY : new ResourceLifecycle(common);
    }
}
