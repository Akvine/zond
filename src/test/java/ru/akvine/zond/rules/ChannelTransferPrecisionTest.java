package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.BufferReadBeforeFlipRule;
import ru.akvine.zond.rules.logical.InaccessibleBufferArrayRule;
import ru.akvine.zond.rules.logical.PartialChannelWriteRule;
import ru.akvine.zond.rules.logical.PartialFileChannelTransferRule;
import ru.akvine.zond.rules.logical.SilentFileWriteFailureRule;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class ChannelTransferPrecisionTest {
    private static final String METHOD = """
            import java.io.*;
            import java.nio.*;
            import java.nio.channels.*;
            class Codec {
                public void copy(WritableByteChannel output, FileChannel file, FileChannel channel,
                                 ByteBuffer other, byte[] input) throws IOException {
                    ByteBuffer data = ByteBuffer.allocate(16);
                    %s
                }
            }
            """;

    public static final class LimitedChannel implements WritableByteChannel {
        private boolean open = true;
        private int total;

        @Override
        public int write(ByteBuffer data) {
            int accepted = Math.min(2 - total, data.remaining());
            data.position(data.position() + accepted);
            total += accepted;
            return accepted;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }
    }

    public static final class FailedOutput extends OutputStream {
        @Override
        public void write(int value) throws IOException {
            throw new IOException("closed output");
        }
    }

    @Test
    public void fileTransferCanReturnOnlyAPrefix(@TempDir Path temp) throws IOException {
        Path input = Files.write(temp.resolve("example.dat"), new byte[]{1, 2, 3, 4, 5});
        try (FileChannel file = FileChannel.open(input); LimitedChannel output = new LimitedChannel()) {
            assertThat(file.transferTo(0, file.size(), output)).isEqualTo(2);
            assertThat(file.position()).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"output.write(data);", "file.write(ByteBuffer.wrap(input));",
            "if (data.hasRemaining()) { output.write(data); }",
            "while (other.hasRemaining()) { output.write(data); }"})
    public void checksTheBufferThatIsActuallyPassedToWrite(String statement) {
        assertThat(check(new PartialChannelWriteRule(), statement)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"while(data.hasRemaining()) { output.write(data); }",
            "do { output.write(data); } while(data.remaining()>0);",
            "ByteBuffer alias=data; while (alias.hasRemaining()) { output.write(data); }",
            "output.write(data); if (data.hasRemaining()) { register(data); }",
            "int n=output.write(data); inspect(n);",
            "OutputStream stream=next(); stream.write(input);",
            "if (false) { output.write(data); }"})
    public void respectsDrainingAndNonChannelSinks(String statement) {
        assertThat(check(new PartialChannelWriteRule(), statement)).isEmpty();
    }

    @Test
    public void transferCountContractDiffersFromInputStream() {
        PartialFileChannelTransferRule rule = new PartialFileChannelTransferRule();
        assertThat(check(rule, "file.transferTo(0, file.size(), output);")).hasSize(1);
        assertThat(check(rule, "file.transferFrom(channel, 0, 100);")).hasSize(1);
        assertThat(check(rule, "file.transferTo(0, file.size(), output); check(file.position());")).hasSize(1);
        assertThat(check(rule, "file.transferFrom(channel, 0, 100); check(file.position());")).hasSize(1);
        assertThat(check(rule, "file.transferTo(0, file.size(), channel); check(channel.position());")).isEmpty();
        assertThat(check(rule, "long n = file.transferTo(0, file.size(), output); check(n);")).isEmpty();
        assertThat(check(rule, "file.transferFrom(channel, 0, 0);")).isEmpty();
        assertThat(check(rule, "InputStream stream=next(); stream.transferTo(out);")).isEmpty();
        assertThat(check(rule, "file.transferFrom(channel, 0, 100); check(file.size());")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"data.putInt(4); consume(data.getInt());", "data.put(input); data.get(input);",
            "file.read(data); output.write(data);", "ByteBuffer alias=data; alias.put(input); output.write(data);",
            "file.read(data); while(data.hasRemaining()) { consume(data.get()); }"})
    public void readingStartsAtTheEndOfNewData(String statement) {
        assertThat(check(new BufferReadBeforeFlipRule(), statement)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"data.putInt(4); data.flip(); consume(data.getInt());",
            "data.putInt(4); consume(data.getInt(0));", "data.put(input); data.get(0,input);",
            "data.putInt(0, 4); consume(data.getInt());",
            "data.put(input); data.position(0); output.write(data);", "output.write(ByteBuffer.wrap(input));",
            "data.put(input); prepare(data); output.write(data);", "data.put(input); consume(other.get());",
            "ByteBuffer alias=data; alias.put(input); data.rewind(); consume(alias.getInt());",
            "file.read(data); data.flip(); while(data.hasRemaining()) { consume(data.get()); }"})
    public void honorsPositionChangesAbsoluteOperationsAndIndependentBuffers(String statement) {
        assertThat(check(new BufferReadBeforeFlipRule(), statement)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ByteBuffer.allocateDirect(5).array();", "data.asReadOnlyBuffer().array();",
            "ByteBuffer buf=ByteBuffer.allocateDirect(4); buf.duplicate().arrayOffset();",
            "ByteBuffer buf=data.asReadOnlyBuffer(); ByteBuffer alias=buf; alias.slice().array();"})
    public void rejectsDirectOrReadOnlyArrays(String statement) {
        assertThat(check(new InaccessibleBufferArrayRule(), statement)).hasSize(1);
    }

    @Test
    public void honorsHasArrayGuardsAndActualJdkBufferBehavior() {
        InaccessibleBufferArrayRule rule = new InaccessibleBufferArrayRule();
        String prelude = "ByteBuffer view = data.asReadOnlyBuffer(); ";
        assertThat(check(rule, prelude + "if (view.hasArray()) { use(view.array()); }")).isEmpty();
        assertThat(check(rule, prelude + "if (!view.hasArray()) { return; } use(view.array());")).isEmpty();
        assertThat(check(rule, prelude + "if (other.hasArray()) { use(view.array()); }")).hasSize(1);
        assertThat(check(rule, "data.duplicate().array();")).isEmpty();
        assertThatThrownBy(() -> ByteBuffer.allocateDirect(1).array())
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ByteBuffer.allocate(1).asReadOnlyBuffer().array())
                .isInstanceOf(ReadOnlyBufferException.class);
    }

    @Test
    public void fileSuccessDependsOnCheckingTheRightWriter() {
        String code = """
                import java.io.*;
                class Export {
                    public boolean save(File file, PrintWriter other) throws IOException {
                        try (PrintWriter output=new PrintWriter(file)) {
                            output.println("content");
                            return true;
                        }
                    }
                }
                """;
        SilentFileWriteFailureRule rule = new SilentFileWriteFailureRule();
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("return true;", "output.checkError(); return true;"))))
                .hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("return true;",
                "markExported(); if (output.checkError()) { return false; } return true;")))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("return true;", "if (other.checkError()) { return false; } return true;"))))
                .hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("return true;", "if (output.checkError()) { return false; } return true;"))))
                .isEmpty();
        assertThat(rule.checkContext(sample(code.replace("return true;", "return !output.checkError();")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("new PrintWriter(file)", "new PrintWriter(new StringWriter())"))))
                .isEmpty();
        try (PrintWriter sink = new PrintWriter(new FailedOutput())) {
            sink.println("data");
            assertThat(sink.checkError()).isTrue();
        }
    }

    private List<Violation> check(EnterpriseRule rule, String body) {
        return rule.checkContext(sample(METHOD.formatted(body)));
    }
}
