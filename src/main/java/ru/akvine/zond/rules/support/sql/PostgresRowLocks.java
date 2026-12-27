package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.RelationalQueries.Kind;
import ru.akvine.zond.rules.support.sql.SelectFunctions.Call;
import ru.akvine.zond.rules.support.sql.SelectTables.Source;

import java.util.HashSet;
import java.util.Set;

/** Проверяет уровень запроса и сторону внешнего JOIN, на которую распространяется блокировка строк. */
public final class PostgresRowLocks {
    private static final Set<String> SET = Set.of("union", "intersect", "except");

    private PostgresRowLocks() {
    }

    public static void inspect(SelectBlock block, SelectFunctions functions) {
        QuerySpan lock = block.part("for");
        int begin = lock.start();
        SqlTokens sql = block.sql();
        if (lock.empty()) {
            return;
        }
        if (sql.is(begin, "no")) {
            begin++;
        }
        if (sql.is(begin, "key")) {
            begin++;
        }
        if (!sql.is(begin, "share") && !sql.is(begin, "update")) {
            return;
        }
        String reason = restriction(block, functions, begin + 1);
        if (!reason.isEmpty()) {
            block.report(Kind.ROW_LOCK, "PostgreSQL не может заблокировать строки " + reason
                    + ". Блокируйте исходные записи до агрегации или уточните таблицу в FOR ... OF.");
        }
    }

    private static String restriction(SelectBlock block, SelectFunctions functions, int after) {
        if (block.distinct()) {
            return "после DISTINCT";
        }
        if (functions.grouped() || !block.part("group").empty() || !block.part("having").empty()) {
            return "при группировке или агрегации";
        }
        if (functions.calls().stream().anyMatch(Call::window)) {
            return "при вычислении оконной функции";
        }
        SqlTokens sql = block.sql();
        int previous = block.start() - 1;
        if (sql.is(previous, "all") || sql.is(previous, "distinct")) {
            previous--;
        }
        if (SET.contains(sql.symbol(previous)) || SET.contains(sql.symbol(block.end()))) {
            return "в результате UNION, INTERSECT или EXCEPT";
        }
        Set<String> targets = new HashSet<>();
        if (sql.is(after, "of")) {
            int end = block.part("for").end();
            for (int i = after + 1; i < end && sql.identifier(i); i += 2) {
                targets.add(sql.name(i));
                if (!sql.is(i + 1, ",")) {
                    break;
                }
            }
        }
        for (Source source : block.tables().sources()) {
            if (block.tables().nullable(source) && (targets.isEmpty() || targets.contains(source.alias()))) {
                return "на допускающей NULL стороне внешнего JOIN «" + source.alias() + "»";
            }
        }
        return "";
    }
}
