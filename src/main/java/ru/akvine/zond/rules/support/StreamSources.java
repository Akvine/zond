package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.Set;

/** Транспорт и место создания потока. Наличие буфера определяем по фактической обёртке, а не по типу ссылки. */
public final class StreamSources {
    private static final Set<String> INPUTS = Set.of(
            "getInputStream", "openStream", "getContent", "getErrorStream", "getObjectContent");
    private static final Set<String> OUTPUTS = Set.of("getOutputStream", "getObjectOutputStream");
    private static final Set<String> MEMORY = Set.of(
            "ByteArrayResource", "ByteArrayDataSource", "MockMultipartFile", "MockHttpServletResponse");

    public enum Kind {
        INPUT, OUTPUT, CHANNEL, RANDOM, READER, WRITER, REMOTE_INPUT, REMOTE_OUTPUT;

        public boolean rawFileStream() {
            return this == INPUT || this == OUTPUT;
        }

        public boolean text() {
            return this == READER || this == WRITER;
        }

        public boolean remote() {
            return this == REMOTE_INPUT || this == REMOTE_OUTPUT;
        }

        public boolean accepts(boolean write) {
            return switch (this) {
                case CHANNEL, RANDOM -> true;
                case OUTPUT, WRITER, REMOTE_OUTPUT -> write;
                default -> !write;
            };
        }
    }

    /** В отчёт не переносятся путь к файлу, адрес источника и аргументы конструктора. */
    public record Origin(Expression creation, Kind kind) {
        public String label() {
            if (creation instanceof ObjectCreationExpr object) {
                return object.getType().getNameAsString();
            }
            return creation.asMethodCallExpr().getNameAsString() + "(…)";
        }
    }

    private StreamSources() {
    }

    public static Kind created(ObjectCreationExpr creation) {
        String name = creation.getType().getNameAsString();
        Kind kind = switch (name) {
            case "FileInputStream" -> Kind.INPUT;
            case "FileOutputStream" -> Kind.OUTPUT;
            case "FileReader", "InputStreamReader" -> Kind.READER;
            case "FileWriter", "OutputStreamWriter" -> Kind.WRITER;
            case "RandomAccessFile" -> Kind.RANDOM;
            default -> null;
        };
        return kind != null && creation.getAnonymousClassBody().isEmpty()
                && LibraryTypes.compatible(creation.getType(), "java.io." + name) ? kind : null;
    }

    public static Kind factory(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "newInputStream" -> files(call) ? Kind.INPUT : null;
            case "newOutputStream" -> files(call) ? Kind.OUTPUT : null;
            case "newByteChannel" -> files(call) ? Kind.CHANNEL : null;
            case "open" -> JavaApiTypes.staticOwner(call, "java.nio.channels.FileChannel") ? Kind.CHANNEL : null;
            default -> null;
        };
    }

    public static boolean files(MethodCallExpr call) {
        return JavaApiTypes.staticOwner(call, "java.nio.file.Files");
    }

    public static Kind remote(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (!INPUTS.contains(name) && !OUTPUTS.contains(name)) {
            return null;
        }
        if (call.getScope().flatMap(LocalTypes::typeOf).filter(MEMORY::contains).isPresent()
                || Types.isDeclaredInProject(call)) {
            return null;
        }
        return INPUTS.contains(name) ? Kind.REMOTE_INPUT : Kind.REMOTE_OUTPUT;
    }

    public static boolean channelAdapter(MethodCallExpr call) {
        return (call.getNameAsString().equals("newInputStream") || call.getNameAsString().equals("newOutputStream"))
                && call.getArguments().size() == 1 && JavaApiTypes.staticOwner(call, "java.nio.channels.Channels");
    }
}
