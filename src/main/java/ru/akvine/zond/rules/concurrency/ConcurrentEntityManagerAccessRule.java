package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.Node;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.List;
import java.util.Optional;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ConcurrentEntityManagerAccessRule extends EnterpriseRule {
    public ConcurrentEntityManagerAccessRule() {
        super(RuleCodes.CONCURRENT_ENTITY_MANAGER_ACCESS_RULE_CODE,
                "Один явно созданный EntityManager используется параллельными задачами",
                ErrorLevel.CRITICAL, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("createEntityManager")
                .forEach(
                        create ->
                                assigned(create)
                                        .ifPresent(
                                                em -> {
                                                    Node owner =
                                                            em.findAncestor(MethodDeclaration.class)
                                                                    .map(Node.class::cast)
                                                                    .orElseGet(
                                                                            () ->
                                                                                    em.findAncestor(
                                                                                                    ClassOrInterfaceDeclaration
                                                                                                            .class)
                                                                                            .map(
                                                                                                    Node
                                                                                                                    .class
                                                                                                            ::cast)
                                                                                            .orElse(
                                                                                                    em));
                                                    List<MethodCallExpr> uses =
                                                            inside(owner)
                                                                    .filter(
                                                                            c ->
                                                                                    c.getScope()
                                                                                                            .flatMap(
                                                                                                                    LocalTypes
                                                                                                                            ::findDeclaration)
                                                                                                            .orElse(
                                                                                                                    null)
                                                                                                    == em
                                                                                            && !CodeContexts
                                                                                                    .isUnderExplicitLock(
                                                                                                            c))
                                                                    .toList();
                                                    for (MethodCallExpr c : uses) {
                                                        Optional<MethodCallExpr> dispatch =
                                                                c.findAncestor(
                                                                        MethodCallExpr.class,
                                                                        Evidence::asyncCall);
                                                        if (dispatch.isEmpty()
                                                                || Nodes.isInside(
                                                                        create, dispatch.get())) {
                                                            continue;
                                                        }
                                                        if (Loops.isRepeated(dispatch.get())
                                                                || uses.stream()
                                                                        .anyMatch(
                                                                                other ->
                                                                                        before(
                                                                                                        dispatch
                                                                                                                .get(),
                                                                                                        other)
                                                                                                && !waited(
                                                                                                        dispatch
                                                                                                                .get(),
                                                                                                        other))) {
                                                            scan.report(
                                                                    c,
                                                                    "Создавайте отдельный EntityManager для каждого потока");
                                                            break;
                                                        }
                                                    }
                                                }));
    }
}
