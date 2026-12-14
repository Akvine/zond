package ru.akvine.zond.rules.flow;

import org.junit.jupiter.api.Test;
import java.util.*;

import static com.github.javaparser.ast.expr.BinaryExpr.Operator.*;
import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

class RefinementTest {
    @Test
    public void interpolantNeedsAllOriginalPremisesAndPreservesWraparound() {
        Input x = new Input("x",Kind.INT);
        Input local = new Input("tmp",Kind.INT);
        Operation plus = new Operation(x,PLUS,new Literal(1,false));
        Fact assign = new Fact(new Comparison(local,EQUALS,plus),Set.of(local,x),4,true);
        Fact condition = new Fact(new Comparison(local,EQUALS,new Literal(Integer.MIN_VALUE,false)),Set.of(local),2,false);
        List<Fact> path=List.of(assign,condition);
        Map<Input, IntegralRange> domains=Map.of(x,IntegralRange.full(false),local,IntegralRange.full(false));
        Comparison goal=new Comparison(x,EQUALS,new Literal(Integer.MAX_VALUE,false));
        Comparison another=new Comparison(x,GREATER,new Literal(0,false));
        for (boolean incremental : List.of(false,true)) {
            try (Z3Backend backend = new Z3Backend(new SmtOptions(true,2000,40,incremental,true,true))) {
                assertThat(backend.classify(new SmtBackend.Query(path,domains,goal)).verdict()).isEqualTo(SmtBackend.Verdict.ALWAYS);
                assertThat(backend.interpolants()).isPositive();
                assertThat(backend.classify(new SmtBackend.Query(path,domains,another)).verdict()).isEqualTo(SmtBackend.Verdict.ALWAYS);
                assertThat(backend.reused()).isEqualTo(1);
                assertThat(backend.classify(new SmtBackend.Query(List.of(assign),domains,goal)).verdict()).isEqualTo(SmtBackend.Verdict.UNKNOWN);
                assertThat(backend.reused()).isEqualTo(1);
                SmtPath projected=new SmtPath(path).forget("tmp");
                assertThat(projected.facts()).hasSize(1);
                assertThat(projected.facts().getFirst().inputs()).containsExactly(x);
                assertThat(backend.classify(new SmtBackend.Query(projected.facts(),Map.of(x,domains.get(x)),goal)).verdict())
                        .isEqualTo(SmtBackend.Verdict.ALWAYS);
            }
        }
    }

    @Test
    public void invalidCounterexampleRequiresRefinementBeforeClassification() {
        Input x = new Input("x",Kind.INT);
        Comparison goal = new Comparison(x,EQUALS,new Literal(1,false));
        Fact fact = new Fact(new Comparison(x,GREATER_EQUALS,new Literal(0,false)),Set.of(x),1,false);
        Fact deferred = new Fact(goal,Set.of(x),3,true);
        Map<Input, IntegralRange> domains = Map.of(x,IntegralRange.full(false));
        for (boolean incremental : List.of(false,true)) {
            try (Z3Backend backend = new Z3Backend(new SmtOptions(true,2000,40,incremental,true,true))) {
                SmtBackend.Proof proof = backend.classify(new SmtBackend.Query(List.of(fact,deferred),domains,goal));
                assertThat(proof.verdict()).isEqualTo(SmtBackend.Verdict.ALWAYS);
                assertThat(proof.example()).containsEntry("x","1");
                assertThat(backend.refinements()).isPositive();
                assertThat(backend.classify(new SmtBackend.Query(List.of(fact),domains,goal)).verdict())
                        .isEqualTo(SmtBackend.Verdict.UNKNOWN);
            }
        }
    }
}
