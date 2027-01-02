package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.flow.BytecodeContracts;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Наличие кэша второго уровня в Hibernate 7 не гарантирует попадание в него конкретного ключа. */
public final class HibernateSessionCost {
    private static final Pattern RELEASE = Pattern.compile("([67])\\.\\d+(?:\\.\\d+)?(?:\\.Final)?");
    private static final Set<String> CACHE = Set.of("setCacheMode", "setCacheRetrieveMode");
    private static final Set<String> BATCH = Set.of("setJdbcBatchSize");
    private static final Set<String> WRITES = Set.of("insert", "update", "upsert", "delete");
    private final boolean noSharedCache;

    public HibernateSessionCost(SpringConditions config) {
        noSharedCache = config.setting("spring.jpa.properties.hibernate.cache.use_second_level_cache")
                .or(() -> config.setting("hibernate.cache.use_second_level_cache"))
                .filter("false"::equalsIgnoreCase).isPresent();
    }

    public static int major(MethodCallExpr call) {
        String version = call.findCompilationUnit().flatMap(unit -> unit.findData(BytecodeContracts.KEY))
                .flatMap(contracts -> contracts.api().declaredVersion("org.hibernate.StatelessSession")).orElse("");
        Matcher matcher = RELEASE.matcher(version);
        return matcher.matches() ? Integer.parseInt(matcher.group(1)) : 0;
    }

    public Violation stateless(Violation finding, MethodCallExpr call, long globalBatch) {
        int major = major(call);
        String api = "StatelessSession не сохраняет загруженные объекты в кэше первого уровня.";
        if (call.getNameAsString().equals("get")) {
            if (major == 6) {
                return DatabaseCost.explain(finding, api + " В Hibernate 6 здесь также нет кэша второго уровня.", false);
            }
            if (major == 7) {
                if (bypassesCache(call)) {
                    return DatabaseCost.explain(finding, api + " Чтение кэша второго уровня Hibernate 7 отключено.", false);
                }
                return DatabaseCost.explain(finding, api + " В Hibernate 7 кэш второго уровня может сократить число"
                        + " SQL-запросов. Проверьте настройку кэша сущности и долю промахов.", true);
            }
        }
        if (WRITES.contains(call.getNameAsString())) {
            long width = batchSize(call, -1);
            if (width > 1) {
                return DatabaseCost.explain(finding, api + " При setJdbcBatchSize(" + width
                        + ") и совместимых операциях ориентир по отправкам драйверу равен ceil(N/" + width + ").", true);
            }
            if (major == 7 && globalBatch > 1) {
                return DatabaseCost.explain(finding, api + " В Hibernate 7 настройка hibernate.jdbc.batch_size не действует"
                        + " на StatelessSession. Проверьте явный размер пакета сессии и групповые операции.", false);
            }
        }
        return DatabaseCost.explain(finding, api, false);
    }

    public boolean bypassesCache(MethodCallExpr call) {
        if (noSharedCache) {
            return true;
        }
        Setting value = setting(call, CACHE);
        if (value.argument() == null) {
            return false;
        }
        Expression argument = value.argument();
        String mode = LibrarySymbols.constantName(argument);
        return mode.equals("IGNORE") && LibrarySymbols.constantOwner(argument, "org.hibernate.CacheMode")
                || mode.equals("BYPASS") && LibrarySymbols.constantOwner(argument, "jakarta.persistence.CacheRetrieveMode");
    }

    public static long batchSize(MethodCallExpr call, long fallback) {
        Setting setting = setting(call, BATCH);
        if (setting.argument() == null) {
            return setting.conditional() ? -1 : fallback;
        }
        if (setting.argument().isNullLiteralExpr()) {
            return fallback;
        }
        Long size = ConstantOperations.number(setting.argument());
        return size == null ? -1 : size;
    }

    public record Setting(Expression argument, boolean conditional) {
    }

    /** Учитывается последняя безусловная настройка той же сессии до операции. */
    public static Setting setting(MethodCallExpr operation, Set<String> names) {
        Node root = operation.getScope().flatMap(LocalTypes::aliasRoot).orElse(null);
        Node owner = Nodes.enclosingCallable(operation).orElse(null);
        if (root == null || owner == null || ConstantValues.isReassigned(root)) {
            return new Setting(null, false);
        }
        Setting result = new Setting(null, false);
        for (MethodCallExpr call : owner.findAll(MethodCallExpr.class, site -> names.contains(site.getNameAsString()))) {
            if (call.getArguments().size() != 1 || Nodes.isInNestedScope(call, owner)
                    || call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) != root
                    || ConstantValues.isUnreachable(call, owner)) {
                continue;
            }
            boolean before = call.getEnd().isPresent() && operation.getBegin().isPresent()
                    && call.getEnd().get().isBefore(operation.getBegin().get());
            if (!before) {
                if (Nodes.enclosingLoop(call).filter(loop -> Nodes.isInside(operation, loop)).isPresent()) {
                    return new Setting(null, true);
                }
                continue;
            }
            boolean certain = call.getParentNode().orElse(null) instanceof ExpressionStmt step
                    && step.getParentNode().orElse(null) instanceof BlockStmt block && Nodes.isInside(operation, block);
            result = certain ? new Setting(call.getArgument(0), false) : new Setting(null, true);
        }
        return result;
    }
}
