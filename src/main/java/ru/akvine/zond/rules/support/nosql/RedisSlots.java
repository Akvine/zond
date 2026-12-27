package ru.akvine.zond.rules.support.nosql;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/** Вычисляет слот по правилам Redis Cluster. Сравнение самих тегов дало бы ложные предупреждения при коллизиях. */
public final class RedisSlots {
    private static final String API = "io.lettuce.core.cluster.api.";
    private static final Set<String> FIRST_TWO = Set.of("rename", "renamenx", "smove", "lmove", "blmove",
            "rpoplpush", "brpoplpush", "copy");
    private static final Set<String> ALL_KEYS = Set.of("sdiff", "sdiffstore", "sinter", "sinterstore",
            "sunion", "sunionstore", "pfmerge", "pfcount");
    private static final int PREFIX_MASK = 0x8000;
    private static final int POLYNOMIAL = 0x1021;
    private static final int SLOT_MASK = 16383;

    private RedisSlots() {
    }

    public static void inspect(Review scan) {
        for (SourceFile source : scan.context().sources()) {
            if (source.nodesOf(ClassOrInterfaceType.class).stream()
                    .noneMatch(type -> type.getNameAsString().contains("Cluster"))) {
                continue;
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                String action = call.getNameAsString();
                if (call.getArguments().size() < 2 || !FIRST_TWO.contains(action) && !ALL_KEYS.contains(action)
                        || !call.getScope().filter(RedisSlots::cluster).isPresent()
                        || ConstantValues.isUnreachable(call, source.unit())) {
                    continue;
                }
                checkKeys(scan, call, FIRST_TWO.contains(action) ? 2 : call.getArguments().size());
            }
        }
    }

    private static boolean cluster(Expression client) {
        String name = LocalTypes.typeOf(client).orElse("");
        String api = switch (name) {
            case "RedisClusterCommands", "RedisAdvancedClusterCommands" -> "sync";
            case "RedisClusterAsyncCommands", "RedisAdvancedClusterAsyncCommands" -> "async";
            case "RedisClusterReactiveCommands", "RedisAdvancedClusterReactiveCommands" -> "reactive";
            default -> "";
        };
        return !api.isEmpty() && LibraryTypes.isType(client, API + api + "." + name);
    }

    private static void checkKeys(Review scan, MethodCallExpr call, int keys) {
        int first = -1;
        for (int i = 0; i < keys; i++) {
            Object value = ConstantValues.evaluate(call.getArgument(i)).orElse(null);
            if (!(value instanceof String text)) {
                continue;
            }
            int next = slot(text);
            if (first >= 0 && first != next) {
                scan.reportAt(call, "В Redis Cluster при кодировании UTF-8 ключи попадают в разные слоты ("
                        + first + " и " + next + "). Для " + call.getNameAsString()
                        + " задайте ключам общий непустой тег в фигурных скобках.");
                return;
            }
            first = next;
        }
    }

    /** HASH_SLOT по спецификации Redis для строкового ключа с кодировкой UTF-8. */
    public static int slot(String key) {
        int start = key.indexOf('{');
        int end = start < 0 ? -1 : key.indexOf('}', start + 1);
        String part = end > start + 1 ? key.substring(start + 1, end) : key;
        int crc = 0;
        for (byte value : part.getBytes(StandardCharsets.UTF_8)) {
            crc ^= (value & 0xff) << 8;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & PREFIX_MASK) == 0 ? crc << 1 : (crc << 1) ^ POLYNOMIAL;
            }
        }
        return crc & SLOT_MASK;
    }
}
