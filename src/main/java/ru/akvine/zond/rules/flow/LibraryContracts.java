package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.List;
import java.util.Set;

/** Контракты чистых вызовов с известным владельцем. Проектные реализации имеют приоритет. */
final class LibraryContracts {
    static FlowValue evaluate(MethodCallExpr call, String owner, List<FlowValue> args) {
        String method = call.getNameAsString();
        if (args.isEmpty()) return null;
        FlowValue first = args.getFirst();
        if (Set.of("Objects","java.util.Objects").contains(owner)) {
            if (method.equals("requireNonNullElse") && args.size() == 2) {
                if (first.isNotNull()) return first;
                if (first.isNull() && args.get(1).isNotNull()) return args.get(1);
                return FlowValue.notNull("Objects.requireNonNullElse", call);
            }
            if (method.equals("toString") && args.size() == 2 && first.isNull()) return args.get(1);
        }
        if (Set.of("StringUtils","org.apache.commons.lang3.StringUtils").contains(owner)) {
            if (method.equals("defaultString") && args.size() <= 2) {
                if (first.isNull()) return args.size() == 1 ? SequenceOps.string("") : args.get(1);
                if (first.isNotNull()) return first;
            }
            if (method.equals("length") && args.size() == 1) {
                if (first.isNull()) return FlowValue.number(0,0);
                if (SequenceOps.text(first) != null) return FlowValue.number(SequenceOps.text(first).length(),SequenceOps.text(first).length());
            }
        }
        if (Set.of("Strings","com.google.common.base.Strings").contains(owner) && args.size()==1) {
            if (method.equals("nullToEmpty")) return first.isNull() ? SequenceOps.string("")
                    : first.isNotNull() ? first : FlowValue.notNull("Strings.nullToEmpty",call);
            if (method.equals("emptyToNull") && (first.isNull() || "".equals(SequenceOps.text(first))))
                return FlowValue.nullValue("Strings.emptyToNull",call);
        }
        if (Set.of("Math","java.lang.Math","StrictMath","java.lang.StrictMath").contains(owner)
                && args.size()==2 && first.isConstant() && args.get(1).isConstant()) {
            FlowValue second = args.get(1);
            long a = first.min(), b = second.min();
            boolean wide = first.range().wide() || second.range().wide();
            if (method.equals("floorMod") && b!=0)
                return FlowValue.number(IntegralRange.constant(Math.floorMod(a,b),second.range().wide()));
            if (method.equals("floorDiv") && b!=0)
                return FlowValue.number(IntegralRange.constant(Math.floorDiv(a,b),wide));
        }
        return null;
    }
}
