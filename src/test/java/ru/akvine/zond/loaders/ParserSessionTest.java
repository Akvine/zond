package ru.akvine.zond.loaders;

import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ParserSessionTest {
    @Test
    @Timeout(10)
    public void parallelScanLeavesActiveResolverAloneUntilLastScanFinishes() {
        TypeSolver solver = new ReflectionTypeSolver();
        JavaParserFacade previous = ParserSession.run(() -> {
            JavaParserFacade first = JavaParserFacade.get(solver);
            JavaParserFacade second = CompletableFuture
                    .supplyAsync(() -> ParserSession.run(() -> JavaParserFacade.get(solver)))
                    .join();
            assertThat(second).isSameAs(first);
            assertThat(JavaParserFacade.get(solver)).isSameAs(first);
            return first;
        });
        assertThat(ParserSession.run(() -> JavaParserFacade.get(solver))).isNotSameAs(previous);
    }

    @Test
    public void failureAlsoReleasesTheResolver() {
        TypeSolver solver = new ReflectionTypeSolver();
        JavaParserFacade previous = JavaParserFacade.get(solver);
        assertThatThrownBy(() -> ParserSession.run(() -> {
            assertThat(JavaParserFacade.get(solver)).isSameAs(previous);
            throw new IllegalStateException("scan failed");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(ParserSession.run(() -> JavaParserFacade.get(solver))).isNotSameAs(previous);
    }
}
