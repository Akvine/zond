package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.PersistenceFacts;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class DetachedEntityAfterMergeRule extends EnterpriseRule {
    public DetachedEntityAfterMergeRule() {
        super(RuleCodes.DETACHED_ENTITY_AFTER_MERGE_RULE_CODE,
                "После merge изменяется исходная сущность вместо управляемой копии",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("merge")
                .filter(Evidence::entityManager)
                .filter(c -> c.getArguments().size() == 1)
                .forEach(
                        c -> {
                            Expression original = c.getArgument(0);
                            if (!original.isNameExpr()
                                    || c.getParentNode().orElse(null) instanceof AssignExpr a
                                            && same(original, a.getTarget())) {
                                return;
                            }
                            method(c)
                                    .ifPresent(
                                            m -> {
                                                boolean attached =
                                                        inside(m)
                                                                        .anyMatch(
                                                                                v ->
                                                                                        named(
                                                                                                        v,
                                                                                                        "persist")
                                                                                                && before(
                                                                                                        v,
                                                                                                        c)
                                                                                                && !v.getArguments()
                                                                                                        .isEmpty()
                                                                                                && same(
                                                                                                        original,
                                                                                                        v
                                                                                                                .getArgument(
                                                                                                                        0)))
                                                                || LocalTypes.findInitializer(
                                                                                original)
                                                                        .filter(
                                                                                i ->
                                                                                        i
                                                                                                        instanceof
                                                                                                        MethodCallExpr
                                                                                                                        v
                                                                                                && named(
                                                                                                        v,
                                                                                                        "find",
                                                                                                        "getReference",
                                                                                                        "merge")
                                                                                                && entityManager(
                                                                                                        v))
                                                                        .isPresent();
                                                if (attached
                                                        && inside(m)
                                                                .noneMatch(
                                                                        v ->
                                                                                named(
                                                                                                v,
                                                                                                "detach",
                                                                                                "clear")
                                                                                        && before(
                                                                                                v,
                                                                                                c))) {
                                                    return;
                                                }
                                                inside(m)
                                                        .filter(PersistenceFacts::setter)
                                                        .filter(
                                                                v ->
                                                                        before(c, v)
                                                                                && v.getScope()
                                                                                        .filter(
                                                                                                s ->
                                                                                                        same(
                                                                                                                s,
                                                                                                                original))
                                                                                        .isPresent())
                                                        .filter(
                                                                v ->
                                                                        inside(m)
                                                                                .noneMatch(
                                                                                        w ->
                                                                                                before(
                                                                                                                v,
                                                                                                                w)
                                                                                                        && writes(
                                                                                                                w)
                                                                                                        && w
                                                                                                                .getArguments()
                                                                                                                .stream()
                                                                                                                .anyMatch(
                                                                                                                        x ->
                                                                                                                                same(
                                                                                                                                        x,
                                                                                                                                        original))))
                                                        .findFirst()
                                                        .ifPresent(
                                                                v ->
                                                                        scan.report(
                                                                                v,
                                                                                "Если "
                                                                                        + original
                                                                                        + " отсоединён, изменяйте результат merge"));
                                            });
                        });
    }
}
