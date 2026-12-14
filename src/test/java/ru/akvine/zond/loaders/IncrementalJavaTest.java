package ru.akvine.zond.loaders;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.TodoCommentRule;
import ru.akvine.zond.rules.logical.DivisionByZeroRule;
import ru.akvine.zond.services.Scanner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class IncrementalJavaTest {
    @Test
    public void largeTreesBeyondBudgetDoNotEvictAllEarlierFiles(@TempDir Path root) throws Exception {
        String padding = " ".repeat(480 * 1024);
        for (int i = 0; i < 10; i++) {
            Files.writeString(root.resolve("X" + i + ".java"), "class X" + i + " {}//" + padding);
        }
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        assertThat(loader.load(root).sources()).hasSize(10);
        assertThat(loader.load(root, file -> true, List.of(), 3).sources()).hasSize(10);
        assertThat(loader.cacheHits()).isEqualTo(8);
    }

    public static final class CountingRule extends TodoCommentRule {
        private int calls;

        @Override
        public List<Violation> check(SourceFile source) {
            calls++;
            return super.check(source);
        }
    }

    @Test
    public void reusesOnlyUnchangedSyntaxAndRechecksProjectEffects(@TempDir Path root) throws Exception {
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        CountingRule local = new CountingRule();
        DivisionByZeroRule flow = new DivisionByZeroRule();
        Scanner scanner = new Scanner(loader, new FileSystemConfigLoader(), new FileSystemTextFileLoader(),
                List.of(local, flow), (n, total, rule) -> {}, RuleSettings.empty());
        Path helper = root.resolve("Helper.java");
        Path caller = root.resolve("Use.java");
        String zero = "class Helper { static int divisor(){return 0;} }";
        Files.writeString(helper, zero);
        Files.writeString(caller, "class Use { int run(){ return 12 / Helper.divisor(); } }");
        ScanResult first = scanner.scan(root);
        assertThat(first.violations()).extracting(Violation::file).containsExactly(caller);
        assertThat(local.calls).isEqualTo(2);
        assertThat(scanner.scan(root).violations()).isEqualTo(first.violations());
        assertThat(local.calls).isEqualTo(2);
        assertThat(loader.cacheHits()).isEqualTo(2);

        FileTime stamp = Files.getLastModifiedTime(helper);
        Files.writeString(helper, zero.replace('0', '1'));
        Files.setLastModifiedTime(helper, stamp);
        assertThat(scanner.scan(root).violations()).isEmpty();
        assertThat(loader.cacheHits()).isEqualTo(3);
        assertThat(local.calls).isEqualTo(3);
        local.setSettings(RuleSettings.empty());
        scanner.scan(root);
        assertThat(local.calls).isEqualTo(5);

        Files.writeString(helper, "broken {");
        assertThat(scanner.scan(root).failedFiles()).containsExactly(helper);
        Files.delete(helper);
        assertThat(scanner.scan(root).violations()).isEmpty();
    }

    @Test
    public void settingsChangesKeepOnlyTheLatestResultOfEachRule(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("X.java"), "// TODO improve\nclass X {}");
        SourceFile source = new FileSystemSourceLoader().load(root).sources().getFirst();
        CountingRule rule = new CountingRule();
        RuleSettings first = RuleSettings.empty();

        rule.setSettings(first);
        List<Violation> issues = IncrementalJava.check(rule, source);
        assertThat(issues).hasSize(1);
        assertThat(IncrementalJava.check(rule, source)).isEqualTo(issues);
        assertThat(rule.calls).isOne();
        rule.setSettings(RuleSettings.empty());
        assertThat(IncrementalJava.check(rule, source)).isEqualTo(issues);
        rule.setSettings(first);
        assertThat(IncrementalJava.check(rule, source)).isEqualTo(issues);
        assertThat(rule.calls).isEqualTo(3);
    }

    @Test
    public void clonesPositionsCommentsAndSolverWithoutSharingMutableData(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("X.java"), "// TODO fix\r\nclass X {\r\n  int x(){return 1;}\r\n}");
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        SourceFile first = loader.load(root).sources().getFirst();
        first.nodesOf(MethodDeclaration.class).getFirst().setName("changed");
        SourceFile second = loader.load(root, file -> true, List.of(), 3).sources().getFirst();
        assertThat(second.unit()).isNotSameAs(first.unit());
        assertThat(second.unit().getData(FileSystemSourceLoader.TYPE_SOLVER))
                .isNotSameAs(first.unit().getData(FileSystemSourceLoader.TYPE_SOLVER));
        assertThat(second.nodesOf(MethodDeclaration.class).getFirst().getNameAsString()).isEqualTo("x");
        assertThat(second.nodesOf(MethodDeclaration.class).getFirst().getBegin().orElseThrow().line).isEqualTo(3);
        assertThat(second.unit().getAllContainedComments()).hasSize(1);
        assertThat(second.unit().getTokenRange()).isEmpty();
        ReflectionTestUtils.setField(loader, "incremental", false);
        SourceFile fresh = loader.load(root).sources().getFirst();
        assertThat(loader.cacheHits()).isOne();
        assertThat(second.text()).isEqualTo(fresh.text());
        assertThat(second.unit().getRange()).isEqualTo(fresh.unit().getRange());
    }
}
