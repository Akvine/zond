package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.JdbcBindings;
import ru.akvine.zond.rules.support.JdbcClientCall;
import ru.akvine.zond.rules.support.JdbcClientSettings;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryOptions;

import java.util.ArrayList;
import java.util.List;

/** Развилки при заполнении StatementSpec. Для каждой привязки сохраняется условие, при котором она действует. */
public final class ClientReads {
    private static final int MAX_PATHS = 12;

    public record Path(ReadConditions condition, List<MethodCallExpr> settings) {
    }

    private ClientReads() {
    }

    public static List<ReadUse> at(MethodCallExpr call, ReadSource source, ReadValue receiver, MethodDeclaration summary,
                                    ReadConditions condition) {
        JdbcClientCall command = source.command();
        List<MethodCallExpr> settings = JdbcClientSettings.at(command, call);
        if (settings == null) {
            return List.of();
        }
        List<Path> paths = List.of(new Path(condition, new ArrayList<>()));
        for (MethodCallExpr setting : settings) {
            if (Nodes.isInside(setting, call) || QueryOptions.dominates(setting, call)) {
                for (Path path : paths) {
                    path.settings().add(setting);
                }
            } else {
                if (!ReadPaths.sameExecution(setting, call)) {
                    return List.of();
                }
                ReadConditions branch = ReadConditions.at(setting, ReadUse.naming(summary));
                if (branch.facts().isEmpty()) {
                    return List.of();
                }
                paths = fork(paths, setting, branch);
                if (paths.isEmpty() || paths.size() > MAX_PATHS) {
                    return List.of();
                }
            }
        }
        List<ReadUse> uses = new ArrayList<>();
        for (Path path : paths) {
            JdbcBindings bindings = JdbcBindings.from(path.settings());
            List<ReadValue> values = ReadArguments.client(bindings, command, summary);
            if (values != null) {
                uses.add(ReadUse.direct(call, source, receiver, values, path.condition()));
            }
        }
        return uses;
    }

    public static List<Path> fork(List<Path> paths, MethodCallExpr setting, ReadConditions branch) {
        List<Path> combined = new ArrayList<>();
        ReadConditions skipped = branch.withoutWrite();
        for (Path path : paths) {
            ReadConditions take = path.condition().and(branch);
            ReadConditions pass = path.condition().and(skipped);
            if (pass.possible()) {
                combined.add(new Path(pass, new ArrayList<>(path.settings())));
            }
            if (take.possible()) {
                path.settings().add(setting);
                combined.add(new Path(take, path.settings()));
            }
        }
        return combined;
    }
}
