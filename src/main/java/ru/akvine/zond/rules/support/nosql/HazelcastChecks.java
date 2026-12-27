package ru.akvine.zond.rules.support.nosql;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.NumericTypes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Review;

import java.util.List;
import java.util.Set;

/** Контракты Hazelcast. При отсутствии типов Hazelcast общий анализ операций Map ничего не меняет. */
public final class HazelcastChecks {
    public enum Kind { COPY, ENTRY, NULL, BACKUPS }

    private static final String CONFIG = "com.hazelcast.config.MapConfig";
    private static final Set<String> TYPES = Set.of("IMap", "EntryProcessor", "MapConfig");
    private static final Set<String> READ = Set.of("get", "getAsync", "containsKey", "containsValue", "remove",
            "delete", "lock", "tryLock", "unlock", "evict", "getEntryView", "removeAsync");
    private static final Set<String> WRITE = Set.of("put", "set", "putAsync", "setAsync", "replace",
            "putIfAbsent", "putTransient", "tryPut");
    private static final PerSources<List<SourceFile>> SOURCES = new PerSources<>();
    private static final int MAX_BACKUPS = 6;

    private HazelcastChecks() {
    }

    public static void inspect(Review scan, Kind kind) {
        for (SourceFile source : SOURCES.get(scan.context().sources(), HazelcastChecks::sources)) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                String name = call.getNameAsString();
                switch (kind) {
                    case COPY -> {
                        if (name.equals("get") && call.getArguments().size() == 1
                                && HazelcastChanges.lost(call, false)) {
                            scan.reportAt(call, "IMap.get возвращает копию. Сохраните изменение через put или "
                                    + "выполните его в EntryProcessor, если нужна атомарность.");
                        }
                    }
                    case ENTRY -> {
                        if (name.equals("getValue") && call.getArguments().isEmpty()
                                && HazelcastChanges.lost(call, true)) {
                            scan.reportAt(call, "После изменения значения в EntryProcessor вызовите entry.setValue, "
                                    + "чтобы Hazelcast зарегистрировал обновление.");
                        }
                    }
                    case NULL -> {
                        if (nullArgument(call) && call.getScope().filter(HazelcastChecks::map).isPresent()
                                && !ConstantValues.isUnreachable(call, source.unit())) {
                            scan.reportAt(call, "Hazelcast IMap не допускает null в качестве ключа или значения.");
                        }
                    }
                    case BACKUPS -> {
                        if (backupSetter(call) && excessive(call)
                                && !ConstantValues.isUnreachable(call, source.unit())) {
                            scan.reportAt(call, "В MapConfig число копий не может быть отрицательным. "
                                    + "Сумма синхронных и асинхронных копий не должна превышать 6 уже при вызове сеттера.");
                        }
                    }
                }
            }
        }
    }

    public static boolean map(Expression receiver) {
        return LibraryTypes.isType(receiver, "com.hazelcast.map.IMap")
                || LibraryTypes.isType(receiver, "com.hazelcast.core.IMap");
    }

    private static List<SourceFile> sources(List<SourceFile> files) {
        return files.stream().filter(file -> file.nodesOf(ClassOrInterfaceType.class).stream()
                .anyMatch(type -> TYPES.contains(type.getNameAsString()))).toList();
    }

    private static boolean nullArgument(MethodCallExpr call) {
        String name = call.getNameAsString();
        int n = call.getArguments().size();
        if (n == 0 || !READ.contains(name) && !WRITE.contains(name)) {
            return false;
        }
        int count = name.equals("replace") ? n : WRITE.contains(name) || name.equals("remove") ? Math.min(2, n) : 1;
        for (int i = 0; i < count; i++) {
            Expression argument = LocalTypes.initialExpression(call.getArgument(i));
            if (argument.isNullLiteralExpr() || argument.isCastExpr()
                    && Nodes.unwrap(argument.asCastExpr().getExpression()).isNullLiteralExpr()) {
                return true;
            }
        }
        return false;
    }

    private static boolean backupSetter(MethodCallExpr call) {
        String name = call.getNameAsString();
        return (name.equals("setBackupCount") || name.equals("setAsyncBackupCount"))
                && call.getArguments().size() == 1 && call.getScope().isPresent();
    }

    private static Integer count(MethodCallExpr call) {
        return NumericTypes.intConstant(call.getArgument(0)).orElse(null);
    }

    private static boolean excessive(MethodCallExpr call) {
        Integer count = count(call);
        if (count == null) {
            return false;
        }
        Expression base = Nodes.unwrap(call.getScope().orElseThrow());
        Integer other = null;
        while (base instanceof MethodCallExpr parent && backupSetter(parent)) {
            if (other == null && !parent.getNameAsString().equals(call.getNameAsString())) {
                other = count(parent);
                if (other == null) {
                    return false;
                }
            }
            base = Nodes.unwrap(parent.getScope().orElseThrow());
        }
        if (base instanceof ObjectCreationExpr fresh && LibraryTypes.isType(fresh.getType(), CONFIG)) {
            if (other == null && (fresh.getArguments().isEmpty() || fresh.getArguments().size() == 1
                    && ConstantValues.evaluate(fresh.getArgument(0)).filter(String.class::isInstance).isPresent())) {
                // Новая карта по умолчанию имеет одну синхронную копию.
                other = call.getNameAsString().equals("setBackupCount") ? 0 : 1;
            }
        } else if (!LibraryTypes.isType(base, CONFIG)) {
            return false;
        }
        return count < 0 || count > MAX_BACKUPS || other != null && other >= 0
                && other <= MAX_BACKUPS && other > MAX_BACKUPS - count;
    }
}
