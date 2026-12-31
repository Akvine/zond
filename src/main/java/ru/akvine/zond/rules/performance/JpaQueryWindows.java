package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.DaoApi;
import ru.akvine.zond.rules.support.QueryOptions;
import ru.akvine.zond.rules.support.QuerySettingHistory;
import ru.akvine.zond.rules.support.SharedState;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** История одной настройки Query. Начальная позиция и предел строк меняются независимо. */
public final class JpaQueryWindows {
    private final QueryOptions options;
    private final Map<Node, Map<Node, QuerySettingHistory>> methods = new IdentityHashMap<>();

    public JpaQueryWindows(SourceFile source) {
        this.options = new QueryOptions(source);
    }

    public void add(MethodCallExpr setting) {
        Node root = options.root(setting.getScope().orElseThrow());
        methods.computeIfAbsent(SharedState.execution(setting), ignored -> new IdentityHashMap<>())
                .computeIfAbsent(root, QuerySettingHistory::new).add(setting, QuerySettingHistory.Action.SET);
    }

    public List<PageOffset> reads(SourceFile source) {
        List<PageOffset> offsets = new ArrayList<>();
        for (QuerySettingHistory.Use use : uses(source)) {
            Expression value = use.setting().getArgument(0);
            offsets.add(new PageOffset(use.setting(), value, use.setting().getNameAsString() + "(...)", false, use.execution()));
        }
        return offsets;
    }

    public List<QuerySettingHistory.Use> uses(SourceFile source) {
        if (methods.isEmpty()) {
            return List.of();
        }
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (!DaoApi.jpaExecution(call.getNameAsString()) || call.getScope().isEmpty()) {
                continue;
            }
            Map<Node, QuerySettingHistory> histories = methods.get(SharedState.execution(call));
            if (histories == null) {
                continue;
            }
            QuerySettingHistory target = histories.get(options.root(call.getScope().get()));
            if (target != null) {
                target.add(call, QuerySettingHistory.Action.EXECUTE);
            }
        }
        List<QuerySettingHistory.Use> result = new ArrayList<>();
        for (Map<Node, QuerySettingHistory> entries : methods.values()) {
            for (QuerySettingHistory history : entries.values()) {
                result.addAll(history.uses());
            }
        }
        return result;
    }
}
