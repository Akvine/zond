package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.AvailableAsStreamLengthRule;
import ru.akvine.zond.rules.logical.PartialReadAsCompleteRule;
import ru.akvine.zond.rules.logical.ReturnedUnfilledInputRule;
import ru.akvine.zond.rules.logical.ShortReadRejectedRule;
import ru.akvine.zond.rules.logical.UncheckedStreamSkipRule;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class InputStreamPrecisionTest {
    private static final String METHOD = """
            import java.io.*;
            class Codec {
                public byte[] read(InputStream input) throws IOException {
                    %s
                }
            }
            """;

    public static final class Fragmented extends ByteArrayInputStream {
        public Fragmented(byte[] body) {
            super(body);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            return super.read(buffer, offset, Math.min(2, length));
        }
    }

    @Test
    public void shortReadMayOccurBeforeTheEndOfValidInput() throws IOException {
        byte[] source = {3, 5, 0, 7};
        byte[] block = new byte[source.length];
        Fragmented stream = new Fragmented(source);
        assertThat(stream.read(block)).isEqualTo(2);
        assertThat(stream.available()).isEqualTo(2);
        assertThat(block).isNotEqualTo(source);
        try (DataInputStream whole = new DataInputStream(new Fragmented(source))) {
            whole.readFully(block);
        }
        assertThat(block).isEqualTo(source);
    }

    @Test
    public void distinguishesAnUnfilledArrayFromAPreallocatedScratchBuffer() {
        String body = """
                byte[] result;
                try {
                    result = new byte[input.available()];
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
                return result;
                """;
        ReturnedUnfilledInputRule rule = new ReturnedUnfilledInputRule();
        assertThat(check(rule, body)).hasSize(1);
        assertThat(check(new AvailableAsStreamLengthRule(), body)).isEmpty();
        assertThat(check(rule, body.replace("return result;", "readInto(input, result); return result;"))).isEmpty();
        assertThat(check(rule, body.replace("return result;", "byte[] alias=result; fill(alias); return result;")))
                .isEmpty();
        assertThat(check(rule, body.replace("return result;", "result = input.readAllBytes(); return result;")))
                .isEmpty();
        assertThat(rule.checkContext(sample(METHOD.formatted(body).replace("byte[] read(", "byte[] allocateBuffer("))))
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"return input.readNBytes(input.available());",
            "int n=input.available(); byte[] b=new byte[n]; input.readNBytes(b,0,n); return b;",
            "byte[] b=new byte[input.available()]; new DataInputStream(input).readFully(b); return b;",
            "while (input.available()>0) { use(input.read()); } return bytes();",
            "while (0 != input.available()) { use(input.read()); } return bytes();"})
    public void availableIsAnEstimate(String body) {
        assertThat(check(new AvailableAsStreamLengthRule(), body)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ByteArrayOutputStream o=new ByteArrayOutputStream(input.available()); input.transferTo(o); return o.toByteArray();",
            "int estimate=input.available(); return input.readAllBytes();",
            "InputStream memory = new ByteArrayInputStream(input.readAllBytes()); return memory.readNBytes(memory.available());",
            "if (input.available()>0) { return input.readNBytes(1); } return empty();",
            "int length=other.available(); return input.readNBytes(length);"})
    public void doesNotAssumeAnEstimateIsUsedAsAnExactSize(String body) {
        assertThat(check(new AvailableAsStreamLengthRule(), body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"int n=input.read(body); Validate.isTrue(n == length);",
            "if(input.read(body,0,body.length) < 6) { throw new IOException(); }",
            "if(input.read(body,0,body.length) != body.length) { throw new IOException(); }",
            "int n=input.read(body); if(length > n){throw new EOFException();}",
            "int n=input.read(body); Assert.assertFalse(n<length);",
            "int n=input.read(body); if(6 != n){return null;}",
            "int n=input.read(body, 0, length); Assert.state(n==length, \"short\");"})
    public void countsARejectedShortReadAsOneProblem(String statement) {
        String body = "int length=6; byte[] body=new byte[length]; " + statement + " return body;";
        assertThat(check(new ShortReadRejectedRule(), body)).hasSize(1);
        assertThat(check(new PartialReadAsCompleteRule(), body)).isEmpty();
    }

    @Test
    public void identifiesIndependentFramingOperationsInOneParser() {
        String body = """
                int length = 6;
                byte[] header = new byte[length];
                int used = input.read(header);
                Validate.isTrue(used == length);
                if (input.read(new byte[4]) != 4) { throw new EOFException(); }
                byte[] tail = new byte[8];
                int count = input.read(tail);
                Validate.isTrue(count == tail.length);
                return tail;
                """;
        assertThat(check(new ShortReadRejectedRule(), body))
                .extracting(Violation::line).containsExactlyInAnyOrder(6, 8, 10);
    }

    @ParameterizedTest
    @ValueSource(strings = {"new DataInputStream(input).readFully(body);",
            "int n=input.readNBytes(body, 0, length); if(n!=length){throw new EOFException();}",
            "int n=input.read(body); if(n!=length){new DataInputStream(input).readFully(body,n,length-n);}",
            "int n=input.read(body); if(n<0){return null;} return Arrays.copyOf(body,n);",
            "int n=input.read(body); if(n==body.length){return body;} return null;",
            "int n=input.read(body); if(n<0){return null;} if(n<length){return Arrays.copyOf(body,n);} return body;",
            "int n=input.read(body); if(n<0){return null;} if(n==length){return body;} else {return Arrays.copyOf(body,n);}",
            "int n=input.read(body); if(n<0){return null;} Validate.isTrue(n<=length); return Arrays.copyOf(body,n);",
            "int n=input.read(body); if(n<0){return null;} Validate.isTrue(n<length); return Arrays.copyOf(body,n);",
            "int n=input.read(body); if(n<0){return null;} Assert.assertFalse(n==length); return Arrays.copyOf(body,n);",
            "int p=0; while(p<length){int n=input.read(body,p,length-p); if(n<0){throw new IOException();} p+=n;}",
            "ByteArrayInputStream memory=new ByteArrayInputStream(data); if(memory.read(body) != length){throw new IOException();}"})
    public void validPartialReadsAndCompleteReads(String operation) {
        String body = "int length=6; byte[] body=new byte[length]; " + operation
                + (operation.endsWith(";") && operation.contains("return ") ? "" : " return body;");
        assertThat(check(new ShortReadRejectedRule(), body)).isEmpty();
        assertThat(check(new PartialReadAsCompleteRule(), body)).isEmpty();
    }

    @Test
    public void checksHowManyElementsAreUsedIncludingAliasesInTheLoop() {
        String body = """
                byte[] bytes = new byte[8192];
                byte[] buffer = bytes;
                ByteArrayOutputStream copy = new ByteArrayOutputStream();
                int n;
                while ((n = input.read(buffer)) != -1) {
                    copy.write(bytes, 0, bytes.length);
                }
                return copy.toByteArray();
                """;
        PartialReadAsCompleteRule rule = new PartialReadAsCompleteRule();
        assertThat(check(rule, body)).hasSize(1);
        assertThat(check(rule, body.replace("bytes.length", "n"))).isEmpty();
        assertThat(check(rule, body.replace("bytes, 0, bytes.length", "Arrays.copyOf(buffer,n)"))).isEmpty();
        assertThat(check(rule, body.replace("bytes, 0, bytes.length", "bytes"))).hasSize(1);
    }

    @Test
    public void honorsCharacterStreamsAndRejectsMethodsWithTheSameNameInAUserClass() {
        String code = """
                import java.io.*;
                class Text {
                    public String read(Reader reader) throws IOException {
                        char[] chars = new char[20];
                        int n = reader.read(chars);
                        return new String(chars);
                    }
                }
                """;
        PartialReadAsCompleteRule rule = new PartialReadAsCompleteRule();
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("String(chars)", "String(chars,0,n)")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("import java.io.*;", "import app.Reader;")))).isEmpty();
    }

    @Test
    public void uncheckedSkipNeedsASubsequentReadFromThisStream() {
        UncheckedStreamSkipRule rule = new UncheckedStreamSkipRule();
        String body = "InputStream copy=input; copy.skip(8); return input.readNBytes(4);";
        assertThat(check(rule, body)).hasSize(1);
        assertThat(check(rule, body.replace("skip(8)", "skip(0)"))).isEmpty();
        assertThat(check(rule, body.replace("skip(8)", "skipNBytes(8)"))).isEmpty();
        assertThat(check(rule, body.replace("return input", "input.reset(); return input"))).isEmpty();
        assertThat(check(rule, body.replace("return input", "return other"))).isEmpty();
    }

    private List<Violation> check(EnterpriseRule rule, String body) {
        return rule.checkContext(sample(METHOD.formatted(body)));
    }
}
