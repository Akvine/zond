package ru.akvine.zond.rules.support.io;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

public final class IoTypes {
    private static final Set<String> STREAMS = Set.of("InputStream", "DataInputStream", "ObjectInputStream",
            "ByteArrayInputStream", "BufferedInputStream", "FilterInputStream", "FileInputStream", "PipedInputStream",
            "PushbackInputStream", "SequenceInputStream", "LineNumberInputStream", "StringBufferInputStream");
    private static final Set<String> ZIP = Set.of("ZipInputStream", "GZIPInputStream", "InflaterInputStream",
            "CheckedInputStream", "DeflaterInputStream");
    private static final Set<String> READERS = Set.of("Reader", "InputStreamReader", "BufferedReader", "FileReader",
            "LineNumberReader", "FilterReader", "StringReader", "CharArrayReader", "PipedReader", "PushbackReader");
    private static final Set<String> CHANNELS = Set.of("FileChannel", "SocketChannel", "ByteChannel",
            "SeekableByteChannel", "ReadableByteChannel", "WritableByteChannel", "ScatteringByteChannel",
            "GatheringByteChannel");
    private static final Set<String> BUFFERS = Set.of("ByteBuffer", "CharBuffer", "IntBuffer", "LongBuffer",
            "ShortBuffer", "DoubleBuffer", "FloatBuffer", "MappedByteBuffer");

    private IoTypes() {
    }

    public static boolean input(MethodCallExpr call) {
        return call.getScope().filter(IoTypes::input).isPresent();
    }

    public static boolean input(Expression scope) {
        String name = type(scope);
        if (STREAMS.contains(name)) {
            return LibraryTypes.compatible(scope, name, "java.io." + name);
        }
        if (ZIP.contains(name)) {
            return LibraryTypes.compatible(scope, name, "java.util.zip." + name);
        }
        if ("ServletInputStream".equals(name)) {
            return LibraryTypes.compatible(scope, name, "jakarta.servlet.ServletInputStream")
                    || LibraryTypes.compatible(scope, name, "javax.servlet.ServletInputStream");
        }
        if (Nodes.unwrap(scope) instanceof MethodCallExpr source) {
            return Evidence.named(source, "newInputStream") && Evidence.receiver(source).equals("Files")
                    || Evidence.named(source, "getInputStream")
                    && Set.of("Socket", "SSLSocket", "HttpServletRequest", "ServletRequest", "MultipartFile",
                            "URLConnection", "HttpURLConnection", "InputStreamResource").contains(Evidence.receiverType(source));
        }
        return false;
    }

    public static boolean source(MethodCallExpr call) {
        return call.getScope().filter(scope -> input(scope) || reader(scope)
                || "RandomAccessFile".equals(type(scope))
                && LibraryTypes.compatible(scope, "RandomAccessFile", "java.io.RandomAccessFile")).isPresent();
    }

    public static boolean reader(Expression scope) {
        String name = type(scope);
        return READERS.contains(name) && LibraryTypes.compatible(scope, name, "java.io." + name);
    }

    public static boolean channel(MethodCallExpr call) {
        String name = Evidence.receiverType(call);
        return CHANNELS.contains(name)
                && call.getScope().filter(scope -> LibraryTypes.compatible(scope, name, "java.nio.channels." + name))
                .isPresent();
    }

    public static boolean buffer(Expression value) {
        String name = type(value);
        return BUFFERS.contains(name) && LibraryTypes.compatible(value, name, "java.nio." + name);
    }

    public static boolean bufferFactory(MethodCallExpr call) {
        String receiver = Evidence.receiver(call);
        String name = receiver.startsWith("java.nio.") ? receiver.substring("java.nio.".length()) : receiver;
        return BUFFERS.contains(name) && call.getScope()
                .filter(scope -> LibraryTypes.compatible(scope, name, "java.nio." + name)).isPresent()
                && Evidence.named(call, "allocate", "allocateDirect", "wrap");
    }

    public static boolean inMemory(MethodCallExpr call) {
        Expression scope = call.getScope().orElse(null);
        for (int step = 0; scope != null && step < 4; step++) {
            Expression value = LocalTypes.initialExpression(scope);
            String name = type(value);
            if (Set.of("ByteArrayInputStream", "StringReader", "CharArrayReader").contains(name)) {
                return LibraryTypes.compatible(value, name, "java.io." + name);
            }
            if (!(value instanceof ObjectCreationExpr wrapper) || wrapper.getArguments().isEmpty()
                    || !Set.of("DataInputStream", "BufferedInputStream", "BufferedReader").contains(name)) {
                return false;
            }
            scope = wrapper.getArgument(0);
        }
        return false;
    }

    private static String type(Expression scope) {
        Expression value = Nodes.unwrap(scope);
        return value instanceof ObjectCreationExpr creation ? creation.getType().getNameAsString()
                : LocalTypes.typeOf(value).orElse("");
    }
}
