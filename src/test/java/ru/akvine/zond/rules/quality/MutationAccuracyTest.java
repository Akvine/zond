package ru.akvine.zond.rules.quality;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

public class MutationAccuracyTest {
    @TestFactory
    public List<DynamicTest> classificationsAgreeWithActualOperationsAfterMutationAndRefactoring(@TempDir Path temp)
            throws Exception {
        AccuracyCorpus corpus = RuntimeLabels.generate(temp);
        Map<String, Boolean> observed = new AccuracyRunner(corpus).run();
        List<MutationPrograms.Program> programs = MutationPrograms.generate();
        List<DynamicTest> tests = new ArrayList<>();
        assertThat(corpus.cases()).hasSize(144);
        for (int i = 0; i < programs.size(); i++) {
            MutationPrograms.Program program = programs.get(i);
            AccuracyCorpus.Case sample = corpus.cases().get(i);
            String original = programs.get(program.refactored() ? i - 1 : i).id();
            tests.add(dynamicTest(sample.family() + " / " + sample.id(), () -> {
                assertThat(observed.get(sample.id())).as("%s %s", sample.id(), sample.counters())
                        .isEqualTo(sample.positive()).isEqualTo(observed.get(original));
            }));
        }
        return tests;
    }
}
