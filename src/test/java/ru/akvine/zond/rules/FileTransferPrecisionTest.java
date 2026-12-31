package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.SingleByteIoRule;
import ru.akvine.zond.rules.performance.UnbufferedFileStreamRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class FileTransferPrecisionTest {
    private static final String PROGRAM = """
            import java.io.*;
            import java.nio.*;
            import java.nio.channels.*;
            import java.nio.file.*;
            import static java.nio.file.Files.newInputStream;
            import static java.nio.file.Files.newOutputStream;
            class Transfer {
                public void copy(Path path, int n) throws IOException {
                    InputStream disk = newInputStream(path);
                    InputStream memory = new ByteArrayInputStream(new byte[n]);
                    byte[] block = new byte[4096];
                    %s
                }
                public InputStream pass(InputStream stream) { return stream; }
                public InputStream choose(InputStream stream, boolean buffer) {
                    if (buffer) {
                        return new BufferedInputStream(stream);
                    }
                    return stream;
                }
                public void one(InputStream stream) throws IOException { stream.read(); }
                public void more(InputStream stream, int n) throws IOException {
                    for (int i = 0; i < n; i++) {
                        one(stream);
                    }
                }
            }
            """;

    public static List<Violation> scan(String code) {
        return RuleTests.check(new SingleByteIoRule(21), PROGRAM.formatted(code));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "InputStream in = disk; for (int i=0; i<n; i++) { in.read(); } in = memory;",
            "InputStream in = memory; in = disk; while (in.read() != -1) {}",
            "InputStream in = disk; InputStream alias = in; in = memory; while (alias.read() >= 0) {}",
            "InputStream in = pass(pass(disk)); while (in.read() != -1) {}",
            "InputStream in = choose(disk, false); while (in.read() != -1) {}",
            "InputStream in = memory; if (n>0) { in = disk; while (in.read() != -1) {} }",
            "{InputStream in = memory;} {InputStream in = disk; while (in.read() != -1) {}}",
            "for (int i=0; i<n; i++) { disk.readNBytes(1); }",
            "final int size=1; for (int i=0; i<n; i++) { disk.read(block,0,size); }",
            "byte[] bytes = {0}; for (int i=0; i<n; i++) { disk.read(bytes); }",
            "OutputStream out=newOutputStream(path); for (int i=0; i<n; i++) { out.write((byte)i); }",
            "OutputStream out=newOutputStream(path); for (int i=0; i<n; i++) { out.write(new byte[1]); }",
            "RandomAccessFile file=new RandomAccessFile(path.toFile(), \"r\"); while(file.readUnsignedByte()>0) {}",
            "InputStream in=Channels.newInputStream(FileChannel.open(path)); while (in.read() != -1) {}",
            "one(memory); for (int i=0; i<n; i++) {one(disk);}",
            "more(disk,n);"
    })
    public void rawBytesReachTheRepeatedOperation(String body) {
        assertThat(scan(body)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "InputStream in = memory; for (int i=0; i<n; i++) {in.read();} in = disk;",
            "InputStream in = disk; in = new BufferedInputStream(in); while (in.read() != -1) {}",
            "InputStream in = memory; InputStream alias = in; in = disk; while (alias.read() >= 0) {}",
            "InputStream in = choose(disk,true); while (in.read() >= 0) {}",
            "InputStream in = disk; if (n>0) { in = memory; while (in.read() != -1) {} }",
            "{InputStream in = disk;} {InputStream in = memory; while (in.read() != -1) {}}",
            "while (disk.read(block)>0) {}",
            "OutputStream out=newOutputStream(path); for (int i=0; i<n; i++) { out.write((byte[])block); }",
            "for (int i=0; i<n; i++) { disk.readNBytes(128); }",
            "for (int i=0; i<3; i++) {disk.read();}",
            "for (int i=0; i<n; i++) {disk.read();break;}",
            "for (int i=0; i<n; i++) {if (i==n-1) {disk.read();}}",
            "one(disk); for (int i=0; i<n; i++) {one(memory);}",
            "more(memory,n);",
            "more(disk,2);"
    })
    public void bufferedBulkSingleAndDifferentUsesAreQuiet(String body) {
        assertThat(scan(body)).isEmpty();
    }

    @Test
    public void calleeUsesTheFinalFieldOfTheSelectedInstance() {
        Map<String, String> files = Map.of("Writer.java", """
                import java.io.*;
                final class Writer {
                    private final OutputStream target;
                    public Writer(OutputStream selected) { this.target = selected; }
                    public void dump(int n) throws IOException {
                        for (int i=0; i<n; i++) {
                            this.target.write(i);
                        }
                    }
                }
                """, "Export.java", """
                import java.io.*;
                class Export {
                    public void save(int n) throws IOException {
                        OutputStream store = new FileOutputStream("sensitive-path");
                        new Writer(store).dump(n);
                    }
                }
                """);
        List<Violation> findings = RuleTests.checkProject(new SingleByteIoRule(), files);
        assertThat(findings).singleElement().satisfies(finding -> {
            assertThat(finding.line()).isEqualTo(7);
            assertThat(finding.message()).contains("FileOutputStream").doesNotContain("sensitive-path");
        });
        Map<String, String> safe = Map.of("Writer.java", files.get("Writer.java"), "Export.java",
                files.get("Export.java").replace("new Writer(store)", "new Writer(new BufferedOutputStream(store))"));
        assertThat(RuleTests.checkProject(new SingleByteIoRule(), safe)).isEmpty();
    }

    @Test
    public void aliasesAreGroupedByIdentityEvenWhenCallsDiffer() {
        assertThat(scan("""
                InputStream source = disk;
                InputStream separate = new FileInputStream(path.toFile());
                for (int i=0; i<n; i++) {
                    source.read();
                    disk.readNBytes(1);
                    separate.read();
                }
                """)).hasSize(2);
    }

    @Test
    public void oneByteTransfersDoNotExposeArgumentsOrPaths() {
        List<Violation> result = scan("""
                OutputStream out = new FileOutputStream("private-file-name");
                for (int i=0; i<n; i++) {
                    out.write("private-data".charAt(0));
                }
                """);
        assertThat(result).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("FileOutputStream").doesNotContain("private-file-name", "private-data"));
    }

    @Test
    public void wrapperFollowsOnlyTheValueAtConstruction() {
        String code = """
                import java.io.*;
                class Reader {
                    public DataInputStream wrap(InputStream stream) {
                        return new DataInputStream(stream);
                    }
                    public void use() throws IOException {
                        InputStream ref = new FileInputStream("private-source");
                        InputStream alias = ref;
                        ref = new BufferedInputStream(ref);
                        DataInputStream safe = new DataInputStream(ref);
                        DataInputStream unsafe = wrap(alias);
                        DataInputStream other = wrap(ref);
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new UnbufferedFileStreamRule(), code);
        assertThat(findings).singleElement().satisfies(finding -> {
            assertThat(finding.line()).isEqualTo(4);
            assertThat(finding.message()).contains("BufferedInputStream").doesNotContain("private-source");
        });
        assertThat(RuleTests.check(new UnbufferedFileStreamRule(),
                code.replace("wrap(alias)", "wrap(ref)"))).isEmpty();
    }

    @Test
    public void namesOfProjectClassesAndFactoriesAreNotFileOperations() {
        String code = """
                import java.io.*;
                class FileInputStream extends ByteArrayInputStream {
                    public FileInputStream() { super(new byte[4096]); }
                }
                class Files {
                    public static InputStream newInputStream() { return new FileInputStream(); }
                }
                class DataInputStream {
                    public DataInputStream(InputStream stream) {}
                }
                class Use {
                    public void run(InputStream provided) throws IOException {
                        InputStream first = new FileInputStream();
                        InputStream second = Files.newInputStream();
                        while (first.read() >= 0 && second.read() >= 0 && provided.read() >= 0) {}
                        DataInputStream data = new DataInputStream(new java.io.FileInputStream("file"));
                    }
                }
                """;
        assertThat(RuleTests.check(new SingleByteIoRule(), code)).isEmpty();
        assertThat(RuleTests.check(new UnbufferedFileStreamRule(), code)).isEmpty();
    }

    @Test
    public void repeatedControlDependsOnTheActualOuterFlag() {
        String code = """
                import java.io.*;
                class Pipe {
                    public void one(InputStream source, boolean enabled) throws IOException {
                        if (enabled) {
                            source.read();
                        }
                    }
                    public void dispatch(int count, InputStream target, boolean process) throws IOException {
                        for (int i=0; i<count; i++) {
                            one(target,process);
                        }
                    }
                    public void handle(File file, int n) throws IOException {
                        dispatch(n,new FileInputStream(file),false);
                    }
                }
                """;
        assertThat(RuleTests.lines(new SingleByteIoRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new SingleByteIoRule(), code.replace("file),false", "file),true"))).containsExactly(5);
    }

    @Test
    public void aFlagChoosesWhichAssignmentReachesTheRead() {
        String code = """
                import java.io.*;
                class Pipe {
                    public void one(InputStream source, boolean buffer) throws IOException {
                        InputStream stream;
                        if (buffer) {
                            stream=new BufferedInputStream(source);
                        } else {
                            stream=source;
                        }
                        stream.read();
                    }
                    public void handle(File file, int n) throws IOException {
                        InputStream input=new FileInputStream(file);
                        for (int i=0;i<n;++i) {
                            one(input,true);
                        }
                    }
                }
                """;
        assertThat(RuleTests.check(new SingleByteIoRule(), code)).isEmpty();
        assertThat(RuleTests.check(new SingleByteIoRule(), code.replace("input,true", "input,false"))).hasSize(1);
    }

    @Test
    public void exitsMustPreventTheNextExecutionOnEveryPath() {
        assertThat(scan("for (int i=0;i<n;i++) {disk.read(); if(true) {break;}}")).isEmpty();
        assertThat(scan("for (int i=0;i<n;i++) {disk.read(); if(i==2){return;}else{break;}}")).isEmpty();
        assertThat(scan("for (int i=0;i<n;i++) {disk.read(); if(i==2){break;}}")).hasSize(1);
        assertThat(scan("for (int i=0;i<n;i++) {while(true){disk.read(); if(true){break;}}}")).hasSize(1);
    }

    @Test
    public void repeatedStringCharacterAndCodePointAreIntegersForFileWrites() {
        assertThat(scan("""
                OutputStream out = newOutputStream(path);
                String text = "sample";
                for (int i=0;i<n;i++) {out.write(text.charAt(0));}
                for (int i=0;i<n;i++) {out.write(text.codePointAt(0));}
                for (int i=0;i<n;i++) {out.write(text.codePointBefore(1));}
                """)).hasSize(3);
    }

    @Test
    public void optionalTraceContainsTheCallPathAndNoInputData() {
        String code = PROGRAM.formatted("for (int i=0;i<n;++i){one(disk);}");
        SingleByteIoRule rule = new SingleByteIoRule();
        assertThat(RuleTests.check(rule, code)).singleElement().satisfies(finding -> assertThat(finding.steps()).isEmpty());
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, code)).singleElement().satisfies(finding -> {
            assertThat(finding.steps()).hasSize(4);
            assertThat(finding.steps()).extracting(Violation.Step::action).contains("вызов one(...)");
        });
    }
}
