package ru.akvine.zond.rules.flow;

import com.microsoft.z3.BitVecExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import java.util.*;

/** Для несовместимых A (путь) и B (проверяемая ветвь) строим I = ∃private.A.
 * Подстановка t вместо локальной x при наличии x=t в A точна и для битовых векторов.
 * Тогда A влечёт I, I ∧ B несовместны, в I нет имён, локальных для A.
 * Если исключить все такие имена не удалось, интерполянт не сохраняем. */
final class BitVectorProjection {
    private BitVectorProjection() {}

    public static BoolExpr interpolate(Context ctx, Set<BoolExpr> path, Set<BitVecExpr> locals) {
        if (locals.isEmpty() || locals.size() > 8 || path.size() > 48) {
            return null;
        }
        HashSet<BitVecExpr> remaining = new HashSet<>(locals);
        ArrayList<BoolExpr> clauses = new ArrayList<>(path);
        while (!remaining.isEmpty()) {
            BitVecExpr variable = null;
            Expr<?> replacement = null;
            for (BoolExpr c : clauses) {
                if (!c.isEq()) {
                    continue;
                }
                Expr<?>[] args = c.getArgs();
                for (int i = 0; i < 2; i++) {
                    if (args[i] instanceof BitVecExpr v
                            && remaining.contains(v)
                            && independent(args[1 - i], remaining)) {
                        variable = v;
                        replacement = args[1 - i];
                        break;
                    }
                }
                if (variable != null) {
                    break;
                }
            }
            if (variable == null) {
                return null;
            }
            for (int i = 0; i < clauses.size(); i++) {
                clauses.set(i, (BoolExpr) clauses.get(i).substitute(variable, replacement));
            }
            remaining.remove(variable);
        }
        BoolExpr result = (BoolExpr) ctx.mkAnd(clauses.toArray(BoolExpr[]::new)).simplify();
        return result.isTrue() || result.isFalse() || !independent(result, locals) ? null : result;
    }

    private static boolean independent(Expr<?> root, Set<BitVecExpr> locals) {
        ArrayDeque<Expr<?>> queue = new ArrayDeque<Expr<?>>();
        HashSet<Expr<?>> seen = new HashSet<Expr<?>>();
        queue.add(root);
        while (!queue.isEmpty()) {
            Expr<?> current = queue.removeFirst();
            if (!seen.add(current)) {
                continue;
            }
            if (seen.size() > 256 || locals.contains(current)) {
                return false;
            }
            Collections.addAll(queue, current.getArgs());
        }
        return true;
    }
}
