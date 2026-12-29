package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.logical.NarrowingCastRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class JdbcLengthPrecisionTest {
    private final NarrowingCastRule rule = new NarrowingCastRule();

    @ParameterizedTest
    @ValueSource(strings = {"Blob", "Clob", "NClob"})
    public void verifiesTheReceiverAndDirectionForEveryWidth(String lob) {
        for (String width : List.of("byte", "short", "int")) {
            String owner = switch (width) {
                case "byte" -> "Byte";
                case "short" -> "Short";
                default -> "Integer";
            };
            String source = """
                    import java.sql.%1$s;
                    class Handler {
                        public %2$s read(%1$s a, %1$s b, %2$s cap) throws Exception {
                            %2$s first = a.length() > cap ? cap : (%2$s) a.length();
                            %2$s second = a.length() > cap ? (%2$s) a.length() : cap;
                            %2$s third = cap >= a.length() ? (%2$s) a.length() : cap;
                            %2$s fourth = cap < a.length() ? (%2$s) a.length() : cap;
                            if (a.length() < %3$s.MAX_VALUE + 1L) { return (%2$s) a.length(); }
                            if (a.length() <= %3$s.MAX_VALUE + 1L) { return (%2$s) a.length(); }
                            if (b.length() > %3$s.MAX_VALUE) { return 0; }
                            return (%2$s) a.length();
                        }
                        public %2$s copy(%1$s a, %1$s b) throws Exception {
                            %1$s alias = a;
                            if (alias.length() > %3$s.MAX_VALUE) { return 0; }
                            return (%2$s) a.length();
                        }
                    }
                    """.formatted(lob, width, owner);
            assertThat(RuleTests.lines(rule, source)).as(source).containsExactly(5, 7, 9, 11);
            assertThat(RuleTests.lines(rule, source.replace("alias = a", "alias = b"))).contains(16);
        }
    }

    @Test
    public void verifiesTheInheritedLimitFromAnotherFile() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "Parent.java", "abstract class Parent { protected int maximum; }",
                "Child.java", """
                        import java.sql.Blob;
                        class Child extends Parent {
                            public int read(Blob data) throws Exception {
                                return data.length() > maximum ? maximum : (int) data.length();
                            }
                        }
                        """));
        assertThat(files).allSatisfy(file -> assertThat(rule.check(file)).isEmpty());
    }

    @Test
    public void rejectsMutationAndDeferredReads() {
        String source = """
                import java.sql.Blob;
                import java.util.concurrent.Callable;
                class Handler {
                    public int read(Blob data, int max) throws Exception {
                        if (data.length() > max) { return 0; }
                        data.setBytes(1L, new byte[32]);
                        return (int) data.length();
                    }
                    public Callable<Integer> later(Blob data, int max) throws Exception {
                        if (data.length() > max) { return null; }
                        return () -> (int) data.length();
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(7, 11);
    }
}
