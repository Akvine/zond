package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.NarrowedEndOfStreamRule;
import ru.akvine.zond.rules.logical.ReadLoopWithoutEofRule;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class StreamEndPrecisionTest {
    private static final String METHOD = """
            import java.io.*;
            class Codec {
                public void parse(InputStream input, Reader reader, byte[] block, int remaining) throws IOException {
                    int n;
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "while (input.read() != 0) {}",
            "while ((n = input.read(block)) != 0) { if (n == 0) { break; } }",
            "while ((n = reader.read()) != 'x') { if (n < 0) { log(n); } }",
            "while (remaining > 0) { n = input.read(block); if (n < 0) { continue; } remaining -= n; }",
            "do { n = input.read(block); if (n == 0) { break; } remaining -= n; } while (remaining > 0);",
            "while (remaining > 0) { remaining -= input.skip(remaining); }"
    })
    public void detectsLoopsThatCanContinueAtEndOfStream(String loop) {
        assertThat(RuleTests.lines(new ReadLoopWithoutEofRule(), METHOD.formatted(loop))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "while (input.read() == 0) {}",
            "while ((n = input.read(block)) != 0 && n != -1) {}",
            "while ((n = reader.read()) != 'x') { if (n < 0) { throw new EOFException(); } }",
            "while (remaining > 0) { n = input.read(block); if (n < 0) { break; } remaining -= n; }",
            "while (remaining > 0) { n = input.read(block); if (0 <= n) { remaining -= n; } else { return; } }",
            "do { long step = input.skip(remaining); if (step <= 0) { return; } remaining -= step; } while (remaining > 0);",
            "for (int i = 0; i < 10; i++) { remaining -= input.read(block); }",
            "while (remaining-- > 0) { if (input.read() != 0) { return; } }"
    })
    public void distinguishesExitChecksFromUnrelatedComparisons(String loop) {
        assertThat(RuleTests.lines(new ReadLoopWithoutEofRule(), METHOD.formatted(loop))).isEmpty();
    }

    @Test
    public void customReadProtocolsDoNotInheritTheSentinelByName() {
        String code = """
                class UserReader {
                    public int read() { return 0; }
                    public void drain(UserReader reader) {
                        while (reader.read() != 0) {}
                    }
                }
                """;
        assertThat(RuleTests.lines(new ReadLoopWithoutEofRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new ReadLoopWithoutEofRule(),
                METHOD.formatted("while (input.read() != 0) {}")
                        .replace("import java.io.*;", "import app.InputStream;"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "char ch; while ((ch = (char) reader.read()) != -1) {}",
            "char ch = (char) reader.read(); if (-1 == ch) { return; }",
            "byte value = (byte) input.read(); if (value >= 0) { return; }",
            "byte value; value = (byte) input.read(); if (value == -1) { return; }",
            "if (0 > (char) reader.read()) { return; }"
    })
    public void checksSignOrSentinelAfterNarrowing(String code) {
        assertThat(new NarrowedEndOfStreamRule().checkContext(sample(METHOD.formatted(code)))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "while ((n = reader.read()) != -1) { char ch = (char) n; }",
            "n = input.read(); if (n >= 0) { byte value = (byte) n; }",
            "byte value = (byte) input.read(); if (value == 0) { return; }",
            "char ch = (char) reader.read(); if (ch == 'x') { return; }",
            "byte value = (byte) input.read(); value = 0; if (value < 0) { return; }"
    })
    public void ignoresNarrowingAfterSentinelAndComparisonsToOrdinaryData(String code) {
        assertThat(new NarrowedEndOfStreamRule().checkContext(sample(METHOD.formatted(code)))).isEmpty();
    }

    @Test
    public void verifyLostSentinelsAgainstJdkStreams() throws IOException {
        try (StringReader reader = new StringReader("");
             ByteArrayInputStream input = new ByteArrayInputStream(new byte[]{(byte) 255})) {
            int narrowed = (char) reader.read();
            assertThat(narrowed).isEqualTo(65535);
            int data = input.read();
            int end = input.read();
            assertThat(data).isNotEqualTo(end);
            assertThat((byte) data).isEqualTo((byte) end);
        }
    }
}
