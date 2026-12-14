package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class InverseSideModificationRule extends EnterpriseRule {
    public InverseSideModificationRule() {
        super(RuleCodes.INVERSE_SIDE_MODIFICATION_RULE_CODE,
                "Изменена коллекция mappedBy без установки обратной ссылки у нового объекта",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("add")
                .filter(c -> c.getArguments().size() == 1)
                .forEach(
                        add -> {
                            if (!(add.getScope().orElse(null) instanceof MethodCallExpr getter)
                                    || !getter.getNameAsString().startsWith("get")
                                    || getter.getNameAsString().length() <= 3) {
                                return;
                            }
                            String field =
                                    java.beans.Introspector.decapitalize(
                                            getter.getNameAsString().substring(3));
                            Expression child = add.getArgument(0);
                            if (LocalTypes.findInitializer(child)
                                    .filter(
                                            i ->
                                                    i instanceof ObjectCreationExpr o
                                                            && o.getArguments().isEmpty())
                                    .isEmpty()) {
                                return;
                            }
                            scan.classes()
                                    .find(receiverType(getter))
                                    .flatMap(e -> e.getFieldByName(field))
                                    .map(f -> annotation(f, "OneToMany", "mappedBy"))
                                    .filter(p -> !p.isBlank())
                                    .ifPresent(
                                            p ->
                                                    method(add)
                                                            .filter(
                                                                    m ->
                                                                            inside(m)
                                                                                    .noneMatch(
                                                                                            c ->
                                                                                                    c.getScope()
                                                                                                                            .filter(
                                                                                                                                    s ->
                                                                                                                                            same(
                                                                                                                                                    s,
                                                                                                                                                    child))
                                                                                                                            .isPresent()
                                                                                                                    && c.getNameAsString()
                                                                                                                            .equalsIgnoreCase(
                                                                                                                                    "set"
                                                                                                                                            + p)
                                                                                                            || c
                                                                                                                            != add
                                                                                                                    && c
                                                                                                                            .getArguments()
                                                                                                                            .stream()
                                                                                                                            .anyMatch(
                                                                                                                                    arg ->
                                                                                                                                            same(
                                                                                                                                                    arg,
                                                                                                                                                    child))))
                                                            .filter(
                                                                    m ->
                                                                            m.findFirst(
                                                                                            AssignExpr
                                                                                                    .class,
                                                                                            a ->
                                                                                                    a.getTarget()
                                                                                                            .toString()
                                                                                                            .equals(
                                                                                                                    child
                                                                                                                            + "."
                                                                                                                            + p))
                                                                                    .isEmpty())
                                                            .ifPresent(
                                                                    m ->
                                                                            scan.report(
                                                                                    add,
                                                                                    "Связью владеет поле "
                                                                                            + child
                                                                                            + "."
                                                                                            + p)));
                        });
    }
}
