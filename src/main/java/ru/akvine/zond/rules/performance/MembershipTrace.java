package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.MembershipSources.Repeated;

import java.util.ArrayList;
import java.util.List;

public final class MembershipTrace {
    private MembershipTrace() {
    }

    public static Violation explain(Violation finding, MembershipSources inputs, Repeated search, boolean enabled) {
        return explain(finding, inputs, search, enabled, "источник для поиска", "вызов метода поиска", "линейный поиск");
    }

    public static Violation explain(Violation finding, MembershipSources inputs, Repeated search, boolean enabled,
                                    String sourceLabel, String callLabel, String operation) {
        List<FindingEvidence.Origin> path = new ArrayList<>();
        path.add(position(finding, inputs, search.origin().declaration()));
        path.add(position(finding, inputs, search.loop()));
        for (Expression call : search.path()) {
            path.add(position(finding, inputs, call));
        }
        FindingEvidence.Kind basis = search.path().isEmpty() ? FindingEvidence.Kind.INDIVIDUAL
                : FindingEvidence.Kind.CALL_CHAIN;
        finding = finding.withEvidence(finding.evidence().withKind(basis).withOrigins(path));
        if (!enabled) {
            return finding;
        }
        List<Violation.Step> steps = new ArrayList<>();
        steps.add(step(finding, inputs, search.origin().declaration(), sourceLabel));
        steps.add(step(finding, inputs, search.loop(), "повторная обработка элементов"));
        for (Expression call : search.path()) {
            steps.add(step(finding, inputs, call, callLabel));
        }
        steps.add(new Violation.Step(finding.file(), finding.line(), operation, 0));
        return finding.withSteps(List.copyOf(steps));
    }

    public static FindingEvidence.Origin position(Violation finding, MembershipSources inputs, Node site) {
        return FindingEvidence.Origin.at(inputs.fileOf(site, finding.file()), site);
    }

    public static Violation.Step step(Violation finding, MembershipSources inputs, Node site, String label) {
        int line = site.getBegin().map(position -> position.line).orElse(1);
        return new Violation.Step(inputs.fileOf(site, finding.file()), line, label, 0);
    }
}
