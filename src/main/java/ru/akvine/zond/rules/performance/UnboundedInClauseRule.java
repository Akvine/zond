package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.InvocationFrame;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.SpringDataTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Один параметр-коллекция при формировании SQL может превратиться в длинный список значений IN. */
@Component
public class UnboundedInClauseRule extends AbstractRule implements ProjectRule {
    // Обычный deleteAllById в SimpleJpaRepository удаляет по одному элементу.
    private static final Set<String> BY_ID_METHODS = Set.of("findAllById", "deleteAllByIdInBatch");
    private static final Pattern DERIVED_IN = Pattern.compile(
            "^(find|read|get|query|search|stream|count|exists|delete|remove)\\w*By\\w*[a-z0-9](Not)?In"
                    + "($|And\\p{Upper}.*|Or\\p{Upper}.*|OrderBy.*)");

    public record Risk(Expression input, InListVolume.Origin origin, InvocationFrame frame) {
    }

    @Override
    public String code() {
        return RuleCodes.UNBOUNDED_IN_CLAUSE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Выявляет передачу неограниченного списка параметров в IN из другого запроса или HTTP-запроса";
    }

    @Override
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        CallGraph graph = CallGraph.of(sourceFiles);
        ActiveInvocations calls = new ActiveInvocations(sourceFiles);
        RepositoryCallContracts contracts = new RepositoryCallContracts(graph.classes());
        DataSteps steps = explainPaths() ? new DataSteps(sourceFiles) : null;
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sourceFiles) {
            Map<MethodCallExpr, List<Expression>> bound = InListBindings.executions(source);
            for (MethodCallExpr site : source.nodesOf(MethodCallExpr.class)) {
                List<Expression> inputs = bound.get(site);
                if (inputs == null && !site.getArguments().isEmpty() && repository(site)) {
                    inputs = contracts.inArguments(site, derived(site.getNameAsString()));
                }
                if (inputs == null || inputs.isEmpty() || !ActiveInvocations.active(site)) {
                    continue;
                }
                List<Expression> arguments = inputs;
                Risk risk = calls.first(site, route -> risk(graph, site, arguments, route));
                if (risk != null) {
                    violations.add(report(source, site, risk, steps));
                }
            }
        }
        return violations;
    }

    public static boolean repository(MethodCallExpr call) {
        return Repositories.isRepositoryCall(call) || call.getScope().filter(SpringDataTypes::receiver).isPresent();
    }

    public static boolean derived(String name) {
        return BY_ID_METHODS.contains(name) || DERIVED_IN.matcher(name).matches();
    }

    public static Risk risk(CallGraph graph, MethodCallExpr site, List<Expression> inputs, List<CallGraph.Invocation> route) {
        InvocationFrame frame = InvocationFrame.resolve(graph, site, route);
        if (frame == null) {
            return null;
        }
        for (Expression input : inputs) {
            InListVolume.Origin origin = new InListVolume(graph.classes()).bound(frame.at(input), site);
            if (origin != null) {
                return new Risk(input, origin, frame);
            }
        }
        return null;
    }

    public Violation report(SourceFile source, MethodCallExpr site, Risk risk, DataSteps steps) {
        Expression value = Nodes.unwrap(risk.input());
        String label = value.isNameExpr() ? "'" + value.asNameExpr().getNameAsString() + "'" : "Список";
        String reason = label + " " + risk.origin().reason();
        Violation finding = violation(source, site,
                "Список для IN в '" + Nodes.receiverLabel(site) + "' может превысить лимит параметров запроса. "
                        + reason + ". Уточните лимит СУБД и драйвера. Если предел составляет 1000 значений, "
                        + "рассмотрите подзапрос или Lists.partition с учётом других параметров и логики выборки.");
        if (steps == null) {
            return finding;
        }
        steps.add(risk.origin().site(), reason);
        steps.transfers(risk.origin().frame(), risk.frame(), "списка");
        if (!Nodes.isInside(risk.input(), site)) {
            steps.add(risk.input(), "Привязка параметра запроса");
        }
        steps.add(site, "Подстановка списка в IN");
        return steps.finish(finding);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
