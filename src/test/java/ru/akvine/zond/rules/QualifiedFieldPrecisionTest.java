package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.ReturnStmt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class QualifiedFieldPrecisionTest {
    @Test
    public void selectsTheSameFieldAsTheJavaCompiler(@TempDir Path temp) throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("config/Settings.java", """
                package config;
                public class Settings {
                    public static final String REGION = "north";
                    public static class Limits {
                        public static final int TIMEOUT = 40;
                    }
                    public interface Defaults { int RETRIES = 3; }
                    public interface Backup extends Defaults {}
                    public static class Active extends Limits implements Defaults, Backup {}
                    public static class Local extends Active { public static final int TIMEOUT = 10; }
                }
                """);
        files.put("report/Reader.java", """
                package report;
                import config.Settings;
                import static config.Settings.Active.*;
                import static config.Settings.Local.TIMEOUT;
                import static config.Settings.REGION;
                public class Reader implements Settings.Defaults {
                    public static int inherited() { return Settings.Active.TIMEOUT; }
                    public static int selected() { return TIMEOUT; }
                    public static int full() { return config.Settings.Active.RETRIES; }
                    public static int shortName() { return RETRIES; }
                    public static int shadow() { int TIMEOUT = 1; return TIMEOUT; }
                    public static String text() { return REGION; }
                    public static String local() { String REGION = "west"; return REGION; }
                }
                """);
        files.put("report/Wildcard.java", """
                package report;
                import static config.Settings.Active.*;
                import static config.Settings.Defaults.*;
                public class Wildcard {
                    public static int inherited() { return TIMEOUT; }
                    public static int declaredOnce() { return RETRIES; }
                }
                """);
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, files)) {
            compare(compiled, RuleTests.project(files));
            compare(compiled, new FileSystemSourceLoader().load(temp).sources());
        }
    }

    public static void compare(URLClassLoader compiled, List<SourceFile> sources) throws Exception {
        List<Object> actual = new ArrayList<>();
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                Expression value = method.findFirst(ReturnStmt.class).orElseThrow().getExpression().orElseThrow();
                Class<?> type = compiled.loadClass("report." + source.unit().getType(0).getNameAsString());
                Object expected = type.getMethod(method.getNameAsString()).invoke(null);
                Object result = ConstantValues.evaluate(value).orElse(null);
                actual.add(result);
                assertThat(result).as(method.getNameAsString())
                        .isEqualTo(expected instanceof Integer number ? number.longValue() : expected);
            }
        }
        assertThat(actual).hasSize(9);
    }

    @Test
    public void findsFieldsBehindAliasesAndSkipsMasksAndAnInstanceNamedLikeAType() {
        Map<String, String> sources = Map.of("config/Settings.java", """
                package config;
                public class Settings {
                    private static String password = "private-marker";
                    private static String email = "personal-marker";
                    public static class Inner {
                        public static final String key = password;
                        public static final String contact = email;
                        public static final String token = "***";
                    }
                    public static final String copy = Inner.key;
                }
                """, "report/Reader.java", """
                package report;
                import static config.Settings.Inner.*;
                import static config.Settings.copy;
                import config.Settings;
                public class Reader {
                    private org.slf4j.Logger log;
                    public void report() {
                        log.info("{}", copy);
                        log.info("{}", contact);
                        log.info("{}", config.Settings.Inner.key);
                        log.info("{}", Settings.Inner.token);
                        String contact = "***";
                        log.info("{}", contact);
                    }
                    public static class Safe { public final String copy = "***"; }
                    public void masked() {
                        Safe Settings = new Safe();
                        log.info("{}", Settings.copy);
                    }
                }
                """);
        assertThat(RuleTests.checkProject(new SensitiveDataLoggingRule(), sources))
                .extracting(Violation::line).containsExactlyInAnyOrder(8, 10);
        assertThat(RuleTests.checkProject(new PersonalDataLoggingRule(), sources))
                .extracting(Violation::line).containsExactly(9);
    }

    @Test
    public void doesNotChooseBetweenConflictingImportsOrRecurseOnCycles() {
        String source = """
                package settings;
                import static settings.A.*;
                import static settings.B.*;
                class A { public static final int VALUE = 7; public static final int FIRST = B.SECOND; }
                class B { public static final int VALUE = 2; public static final int SECOND = A.FIRST; }
                class Probe {
                    public int ambiguous() { return VALUE; }
                    public int cyclic() { return A.FIRST; }
                }
                """;
        List<ReturnStmt> reads = RuleTests.parse(Path.of("Probe.java"), source).nodesOf(ReturnStmt.class);
        assertThat(ConstantDeclarations.variable(reads.getFirst().getExpression().orElseThrow())).isEmpty();
        assertThat(ConstantValues.evaluate(reads.getLast().getExpression().orElseThrow())).isEmpty();
    }
}
