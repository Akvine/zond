package ru.akvine.zond.services;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.loaders.*;
import ru.akvine.zond.models.*;
import ru.akvine.zond.models.ScanInsights.Detail;
import ru.akvine.zond.rules.logical.DivisionByZeroRule;

import java.nio.file.*;
import java.util.*;

class InsightsTest {
    @TempDir Path temp;
    private static final String CODE = """
            class Sample {
                static int n() { return 2; }
                static int delta() { return n()-2; }
                int divide() { return 1/delta(); }
            }
            """;

    private Scanner scanner() {
        Scanner scan = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(),List.of(new DivisionByZeroRule()),(n,total,r) -> {},RuleSettings.empty());
        setField(scan,"insights",true);
        setField(scan,"cacheDir",temp.resolve("cache").toString());
        return scan;
    }

    @Test
    public void compareAndReuseWithTransitiveInvalidation() throws Exception {
        Path root = Files.createDirectory(temp.resolve("src"));
        Path source = Files.writeString(root.resolve("Sample.java"),CODE);
        Path snapshot = temp.resolve("initial.txt");
        Scanner first = scanner();
        setField(first,"saveBaseline",snapshot.toString());
        ScanResult result = first.scan(root);
        assertThat(result.violations()).hasSize(1);
        assertThat(Files.readString(snapshot)).doesNotContain("return ");
        Detail original = result.insights().details().values().iterator().next();
        assertThat(original.suggestion()).isNotBlank();
        Files.writeString(source,"\n\n" + CODE);
        Scanner second = scanner();
        setField(second,"baseline",snapshot.toString());
        ScanResult next = second.scan(root);
        assertThat(next.insights().summary()).anyMatch(s -> s.matches("Повторно использовано сводок · [1-9][0-9]*"));
        assertThat(next.insights().details().values()).singleElement().satisfies(d -> {
            assertThat(d.fingerprint()).isEqualTo(original.fingerprint());
            assertThat(d.state()).isEqualTo("unchanged");
        });
        Files.writeString(source,CODE.replace("return 2;", "return 3;"));
        ScanResult changed = second.scan(root);
        assertThat(changed.violations()).isEmpty();
        assertThat(changed.insights().absent()).hasSize(1);
        Files.writeString(source,CODE.replace("int divide","int renamed"));
        assertThat(second.scan(root).insights().details().values()).extracting(ScanInsights.Detail::state).containsExactly("new");
    }

    @Test
    public void persistentSmtProofIncludesPathAndDomain() throws Exception {
        Path root=Files.createDirectory(temp.resolve("src"));
        String program="class Sample { int run(int x,int y){ if(x*y==17)return 1/(x*y-17);return 0;} }";
        Path source=Files.writeString(root.resolve("Sample.java"),program);
        ScanResult first=scanner().scan(root);
        assertThat(first.violations()).hasSize(1);
        ScanResult repeated=scanner().scan(root);
        assertThat(repeated.violations()).extracting(Violation::message).isEqualTo(
                first.violations().stream().map(Violation::message).toList());
        assertThat(repeated.insights().summary()).anyMatch(s -> s.contains("доказательств SMT"));
        Files.writeString(source,program.replace("==17","==18"));
        assertThat(scanner().scan(root).violations()).isEmpty();
    }

    @Test
    public void onlyUnchangedCleanSyntaxIsReusable() throws Exception {
        Path root = Files.createDirectory(temp.resolve("src"));
        Path source = Files.writeString(root.resolve("Sample.java"),CODE);
        java.util.function.Supplier<Scanner> create = () -> {
            Scanner scan = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                    new FileSystemTextFileLoader(),List.of(new ru.akvine.zond.rules.codesmell.TodoCommentRule()),
                    (n,total,r) -> {},RuleSettings.empty());
            setField(scan,"insights",true);
            setField(scan,"cacheDir",temp.resolve("cache").toString());
            return scan;
        };
        assertThat(create.get().scan(root).violations()).isEmpty();
        assertThat(create.get().scan(root).insights().summary()).anyMatch(s -> s.contains("проверок синтаксиса · 1"));
        Files.writeString(source,CODE+"// TODO test");
        assertThat(create.get().scan(root).violations()).hasSize(1);
        assertThat(create.get().scan(root).violations()).hasSize(1);
    }

    @Test
    public void incompleteScanAndInvalidSnapshot() throws Exception {
        Path root = Files.createDirectory(temp.resolve("src"));
        Path source = Files.writeString(root.resolve("Sample.java"),CODE);
        Path snapshot = temp.resolve("baseline.txt");
        Scanner scan = scanner();
        setField(scan,"saveBaseline",snapshot.toString());
        scan.scan(root);
        String old = Files.readString(snapshot);
        setField(scan,"baseline",snapshot.toString());
        Files.writeString(source,"class Sample {}");
        ScanResult partial = scan.scan(root,ScanOptions.defaults().withChangedFiles(Set.of(source)));
        assertThat(partial.insights().absent()).isEmpty();
        assertThat(partial.insights().summary()).anyMatch(s -> s.contains("Неполная проверка"));
        assertThat(Files.readString(snapshot)).isEqualTo(old);
        Files.writeString(snapshot,"unrelated file");
        assertThatThrownBy(() -> scan.scan(root)).isInstanceOf(java.io.UncheckedIOException.class);
        assertThat(Files.readString(snapshot)).isEqualTo("unrelated file");
        setField(scan,"saveBaseline","");
        assertThat(scan.scan(root).insights().summary()).anyMatch(s -> s.contains("Сравнение пропущено"));
    }
}
