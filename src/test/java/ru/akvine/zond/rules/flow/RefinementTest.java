package ru.akvine.zond.rules.flow;

import org.junit.jupiter.api.Test;
import java.util.*;

import static com.github.javaparser.ast.expr.BinaryExpr.Operator.*;
import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

class RefinementTest {
    @Test
    void invalidCounterexampleRequiresRefinementBeforeClassification() {
        var x = new Input("x",Kind.INT);
        var goal = new Comparison(x,EQUALS,new Literal(1,false));
        var fact = new Fact(new Comparison(x,GREATER_EQUALS,new Literal(0,false)),Set.of(x),1,false);
        var deferred = new Fact(goal,Set.of(x),3,true);
        var domains = Map.of(x,IntegralRange.full(false));
        for (boolean incremental : List.of(false,true)) {
            try (var backend = new Z3Backend(new SmtOptions(true,2000,40,incremental,true,true))) {
                var proof = backend.classify(new SmtBackend.Query(List.of(fact,deferred),domains,goal));
                assertThat(proof.verdict()).isEqualTo(SmtBackend.Verdict.ALWAYS);
                assertThat(proof.example()).containsEntry("x","1");
                assertThat(backend.refinements()).isPositive();
                assertThat(backend.classify(new SmtBackend.Query(List.of(fact),domains,goal)).verdict())
                        .isEqualTo(SmtBackend.Verdict.UNKNOWN);
            }
        }
    }
}
