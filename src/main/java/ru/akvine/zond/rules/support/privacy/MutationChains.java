package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LombokAccessors;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.privacy.LocalMutations.Write;

import java.util.ArrayList;
import java.util.List;

/** Различает вызов на локальном объекте и передачу этого объекта в качестве аргумента. */
public final class MutationChains {
    private static final int MAX_CHAIN = 64;

    private MutationChains() {
    }

    public static boolean receiver(MethodCallExpr method, Expression local) {
        Expression scope = method.getScope().map(Nodes::unwrap).orElse(null);
        if (scope == null || !scope.isNameExpr()) {
            return false;
        }
        Node root = LocalTypes.aliasRoot(local).orElse(null);
        return root != null && LocalTypes.aliasRoot(scope).orElse(null) == root;
    }

    public static MethodCallExpr next(MethodCallExpr method) {
        Node part = method;
        while (part.getParentNode().orElse(null) instanceof EnclosedExpr parent) {
            part = parent;
        }
        return part.getParentNode().orElse(null) instanceof MethodCallExpr next && next.getScope().orElse(null) == part
                ? next : null;
    }

    /** Записи в builder читаются в обратной последовательности до конкретного вызова build(). */
    public static boolean collect(Expression local, MethodCallExpr end, List<Write> writes, List<MethodCallExpr> steps) {
        if (writes.size() > MAX_CHAIN) {
            return false;
        }
        for (Write write : writes.reversed()) {
            if (!(write.site() instanceof MethodCallExpr first) || write.conditional(local)) {
                return false;
            }
            if (!receiver(first, local)) {
                // Отдельные setX внутри одной цепочки индексируются и как самостоятельные вызовы.
                if (write.escapes() || first.getScope().filter(Expression::isMethodCallExpr).isEmpty()) {
                    return false;
                }
                continue;
            }
            List<MethodCallExpr> active = new ArrayList<>();
            for (MethodCallExpr call = first; call != null; call = next(call)) {
                if (call.getArguments().isEmpty() && call.getNameAsString().equals(end.getNameAsString())) {
                    break;
                }
                if (call.getArguments().size() != 1 || steps.size() + active.size() >= MAX_CHAIN) {
                    return false;
                }
                active.add(call);
            }
            steps.addAll(active.reversed());
        }
        return true;
    }

    /** Заменяем только доказанные записи через fluent-методы Lombok. Пользовательский метод может менять всё. */
    public static List<Write> normalize(List<Write> writes, Expression local, TypeDeclaration<?> owner) {
        if (writes.isEmpty() || writes.stream().noneMatch(Write::escapes)) {
            return writes;
        }
        List<Write> result = new ArrayList<>();
        LombokAccessors accessors = LombokAccessors.of(owner);
        for (Write write : writes) {
            if (!write.escapes() || !(write.site() instanceof MethodCallExpr call) || !receiver(call, local)) {
                result.add(write);
                continue;
            }
            int depth = 0;
            while (call != null) {
                String name = call.getNameAsString();
                if (call.getArguments().isEmpty() && accessors.readField(name).isPresent()) {
                    break;
                }
                String field = accessors.writtenField(name).orElse(null);
                if (field == null || call.getArguments().size() != 1 || !accessors.chainedSetter(name)
                        || !DeclaredMembers.of(owner).methods(name).isEmpty() || ++depth > MAX_CHAIN) {
                    result.add(write);
                    break;
                }
                result.add(new Write(call, "." + field, null, call.getArgument(0)));
                call = next(call);
            }
        }
        return result;
    }
}
