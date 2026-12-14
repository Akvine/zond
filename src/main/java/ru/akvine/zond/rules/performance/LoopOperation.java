package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import java.util.List;
import java.util.Optional;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.rules.support.CallChains;

/** Два обращения на одной строке независимы. У fluent HTTP API этапы одного запроса имеют общий корень. */
public record LoopOperation(String text, Confidence confidence, Optional<CallChains.Found> chain) {
    public LoopOperation(String text, Confidence confidence) {
        this(text, confidence, Optional.empty());
    }

    public FindingEvidence evidence(Node site) {
        return chain.map(found -> found.evidence(site))
                .orElseGet(() -> FindingEvidence.at(site, FindingEvidence.Kind.INDIVIDUAL, List.of()));
    }
}
