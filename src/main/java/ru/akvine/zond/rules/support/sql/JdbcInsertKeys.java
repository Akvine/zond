package ru.akvine.zond.rules.support.sql;

import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Точная привязка колонок INSERT к параметрам. Поддерживаем один кортеж без UPSERT и дополнительных команд. */
public record JdbcInsertKeys(List<String> parameters, List<List<String>> keys) {
    public static Optional<JdbcInsertKeys> read(DbSchema schema, MethodCallExpr call, boolean named) {
        if (call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        String text = QueryTexts.constant(call.getArgument(0)).orElse("");
        SqlTokens sql = SqlTokens.parse(text);
        if (!sql.singleStatement() || !sql.is(0, "insert") || !sql.is(1, "into") || !sql.identifier(2)
                || !sql.is(3, "(")) {
            return Optional.empty();
        }
        DbSchema.Table table = schema.visibleFrom(call).findDeclaredTable(sql.name(2)).orElse(null);
        if (table == null || table.isOpaque()) {
            return Optional.empty();
        }
        List<String> columns = new ArrayList<>();
        int index = 4;
        while (sql.identifier(index)) {
            String name = sql.name(index);
            if (columns.size() >= 512 || columns.contains(name) || table.findDeclaredColumn(name).isEmpty()) {
                return Optional.empty();
            }
            columns.add(name);
            index++;
            if (!sql.is(index, ",")) {
                break;
            }
            index++;
        }
        if (columns.isEmpty() || !sql.is(index, ")") || !sql.is(index + 1, "values") || !sql.is(index + 2, "(")) {
            return Optional.empty();
        }
        index += 3;
        List<String> parameters = new ArrayList<>();
        Map<String, String> bindings = new HashMap<>();
        for (int position = 1; position <= columns.size(); position++) {
            if (position > 1 && !sql.is(index++, ",")) {
                return Optional.empty();
            }
            if (!sql.has(index)) {
                return Optional.empty();
            }
            String column = columns.get(position - 1);
            SqlTokens.Token token = sql.tokens().get(index);
            String symbol = sql.symbol(index);
            String binding;
            if (named && symbol.startsWith(":") && symbol.length() > 1) {
                binding = text.substring(token.start() + 1, token.end());
            } else if (symbol.equals("?") && text.charAt(token.start()) == '\''
                    || !symbol.isEmpty() && symbol.chars().allMatch(Character::isDigit)
                    || symbol.equals("true") || symbol.equals("false")) {
                // SQL-литерал одинаков для всего пакета и не занимает позицию в PreparedStatement.
                binding = "";
            } else if (!named && symbol.equals("?") && text.charAt(token.start()) == '?') {
                binding = Integer.toString(parameters.size() + 1);
            } else if (symbol.equals("default") || symbol.equals("null")) {
                index++;
                continue;
            } else {
                return Optional.empty();
            }
            bindings.put(column, binding);
            if (!binding.isEmpty()) {
                parameters.add(binding);
            }
            index++;
        }
        if (!sql.is(index, ")") || sql.has(index + 1) && !sql.is(index + 1, ";")) {
            return Optional.empty();
        }
        List<List<String>> keys = new ArrayList<>();
        for (List<String> key : table.declaredUniqueKeys()) {
            if (bindings.keySet().containsAll(key)) {
                keys.add(key.stream().map(bindings::get).filter(binding -> !binding.isEmpty()).toList());
            }
        }
        return keys.isEmpty() ? Optional.empty()
                : Optional.of(new JdbcInsertKeys(List.copyOf(parameters), List.copyOf(keys)));
    }
}
