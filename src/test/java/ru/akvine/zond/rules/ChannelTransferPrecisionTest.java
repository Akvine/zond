package ru.akvine.zond.rules;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.SingleByteIoRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ChannelTransferPrecisionTest {
    private static final String PROGRAM = """
            import java.io.*;
            import java.nio.*;
            import java.nio.channels.*;
            import java.nio.file.*;
            class Dump {
                public void copy(Path source, int n) throws IOException {
                    ByteBuffer single = ByteBuffer.allocate(1);
                    ByteBuffer many = ByteBuffer.allocateDirect(1024);
                    ByteBuffer alias = many;
                    FileChannel file = FileChannel.open(source, StandardOpenOption.READ, StandardOpenOption.WRITE);
                    SeekableByteChannel channel = Files.newByteChannel(source);
                    for (int i=0; i<n; i++) {
                        %s
                    }
                }
            }
            """;

    public static List<Violation> scan(String code) {
        return RuleTests.check(new SingleByteIoRule(), PROGRAM.formatted(code));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "single.clear(); file.read(single);",
            "file.write(single); single.rewind();",
            "file.read(ByteBuffer.wrap(new byte[1]));",
            "file.read(single.duplicate());",
            "channel.read(ByteBuffer.allocateDirect(1));",
            "file.write(many.clear().limit(1));",
            "many.clear(); alias.position(1023); file.read(many);",
            "alias.clear(); alias.put((byte)i); alias.flip(); file.write(many);",
            "many.clear(); many.limit(1); file.read(alias);",
            "channel.read(many); many.clear().limit(1);"
    })
    public void oneByteWindowAcrossIterations(String code) {
        assertThat(scan(code)).singleElement().satisfies(finding -> assertThat(finding.message()).contains("ByteBuffer"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "file.read(single);",
            "file.read(many.clear());",
            "alias.limit(1); many.clear(); channel.read(many);",
            "if (i==1) { single.clear(); } file.read(single);",
            "file.write(many.duplicate());",
            "single.clear(); single.flip(); file.write(single);",
            "single.clear(); single.position(1); file.write(single);",
            "channel.read(ByteBuffer.wrap(new byte[128]));",
            "ByteBuffer other = many.duplicate(); other.limit(1); file.write(many);"
    })
    public void bulkOrExhaustedBuffersDoNotCountAsRepeatedSingleBytes(String code) {
        assertThat(scan(code)).isEmpty();
    }
}
