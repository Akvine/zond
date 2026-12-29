package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.pair;

import java.util.List;

public final class StreamContracts {
    private StreamContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(763, """
                        import java.io.*;
                        class Importer {
                            public byte[] read(InputStream input) throws IOException {
                                return input.readNBytes(input.available());
                            }
                        }
                        """,
                        "input.readNBytes(input.available())", "input.readAllBytes()"),
                pair(764, """
                        import java.io.*;
                        class Attachment {
                            public byte[] load(InputStream input) throws IOException {
                                int length = input.available();
                                byte[] content = new byte[length];
                                return content;
                            }
                        }
                        """,
                        """
                        import java.io.*;
                        class Attachment {
                            public byte[] load(InputStream input) throws IOException {
                                return input.readAllBytes();
                            }
                        }
                        """),
                change(765, """
                        import java.io.*;
                        class Frames {
                            public byte[] header(InputStream stream) throws IOException {
                                byte[] header = new byte[12];
                                int n = stream.read(header);
                                if (n != header.length) { throw new EOFException(); }
                                return header;
                            }
                        }
                        """,
                        "stream.read(header)", "stream.readNBytes(header, 0, header.length)"),
                change(766, """
                        import java.io.*;
                        class Copy {
                            public void copy(InputStream input, OutputStream target) throws IOException {
                                byte[] chunk = new byte[2048];
                                int n;
                                while ((n = input.read(chunk)) != -1) {
                                    target.write(chunk);
                                }
                            }
                        }
                        """,
                        "target.write(chunk)", "target.write(chunk, 0, n)"),
                change(767, """
                        import java.io.*;
                        class Archive {
                            public int tag(InputStream input) throws IOException {
                                input.skip(8);
                                return input.read();
                            }
                        }
                        """,
                        "input.skip(8)", "input.skipNBytes(8)"),
                change(768, """
                        import java.io.IOException;
                        import java.nio.ByteBuffer;
                        import java.nio.channels.WritableByteChannel;
                        class Output {
                            public void send(WritableByteChannel channel, byte[] payload) throws IOException {
                                ByteBuffer data = ByteBuffer.wrap(payload);
                                channel.write(data);
                            }
                        }
                        """,
                        "channel.write(data);",
                        "while (data.hasRemaining()) { if (channel.write(data) == 0) { throw new IOException(); } }"),
                change(769, """
                        import java.io.IOException;
                        import java.nio.channels.*;
                        class Copier {
                            public void copy(FileChannel src, WritableByteChannel dst) throws IOException {
                                long size = src.size();
                                src.transferTo(0, size, dst);
                            }
                        }
                        """,
                        "src.transferTo(0, size, dst);",
                        "if (src.transferTo(0, size, dst) != size) { throw new IOException(); }"),
                change(770, """
                        import java.nio.ByteBuffer;
                        class Header {
                            public int roundTrip(int n) {
                                ByteBuffer buf = ByteBuffer.allocate(4);
                                buf.putInt(n);
                                return buf.getInt();
                            }
                        }
                        """,
                        "return buf.getInt();", "buf.flip(); return buf.getInt();"),
                change(771, """
                        import java.nio.ByteBuffer;
                        class Payload {
                            public byte[] encode(int value) {
                                ByteBuffer data = ByteBuffer.allocateDirect(4);
                                data.putInt(value);
                                return data.array();
                            }
                        }
                        """,
                        "ByteBuffer.allocateDirect(4)", "ByteBuffer.allocate(4)"),
                change(772, """
                        import java.io.*;
                        class Report {
                            public boolean save(File file, String text) throws IOException {
                                try (PrintWriter output = new PrintWriter(file)) {
                                    output.println(text);
                                    return true;
                                }
                            }
                        }
                        """,
                        "return true;", "return !output.checkError();"),
                change(773, """
                        import java.io.*;
                        class Preview {
                            public boolean empty(Reader reader) throws IOException {
                                char first = (char) reader.read();
                                return first == -1;
                            }
                        }
                        """,
                        "char first = (char) reader.read()", "int first = reader.read()"),
                change(1290, """
                        import java.util.List;
                        class Dispatch {
                            public void submit(List<Integer> ids, List<Integer> sent) {
                                ids.stream().map(sent::add).count();
                            }
                        }
                        """, "ids.stream().map(sent::add).count()", "ids.forEach(sent::add)"));
    }
}
