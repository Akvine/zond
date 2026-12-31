package ru.akvine.zond.rules.examples;

import java.util.List;

public final class TimeCostExamples {
    private TimeCostExamples() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                RuleExample.method(1294, "String join(java.util.List<String> rows)",
                        "return rows.stream().reduce(\"\", String::concat);",
                        "return rows.stream().collect(java.util.stream.Collectors.joining());"),
                RuleExample.method(1295, "java.util.List<Integer> top(java.util.List<Integer> rows)",
                        "return rows.stream().sorted().limit(5).toList();",
                        """
                        java.util.PriorityQueue<Integer> best = new java.util.PriorityQueue<>(java.util.Comparator.reverseOrder());
                        for (Integer row : rows) {
                            best.offer(row);
                            if (best.size() > 5) {
                                best.poll();
                            }
                        }
                        return best.stream().sorted().toList();
                        """),
                RuleExample.method(1296, "void order(java.util.List<String> rows)",
                        "rows.sort(java.util.Comparator.comparing(java.time.LocalDate::parse));",
                        """
                        java.util.Map<String,java.time.LocalDate> keys = new java.util.HashMap<>();
                        for (String row : rows) {
                            keys.computeIfAbsent(row, java.time.LocalDate::parse);
                        }
                        rows.sort(java.util.Comparator.comparing(keys::get));
                        """),
                RuleExample.method(1297, "String pick(java.util.List<String> rows, java.util.Random random)",
                        "java.util.List<String> usable = rows.stream().filter(s -> !s.isBlank()).toList(); if (usable.isEmpty()) { return null; } return rows.get(random.nextInt(usable.size()));",
                        "java.util.List<String> usable = rows.stream().filter(s -> !s.isBlank()).toList(); if (usable.isEmpty()) { return null; } return usable.get(random.nextInt(usable.size()));"),
                RuleExample.method(1298, "java.util.List<String> values(java.util.Map<String,java.util.List<String>> groups, String key, java.util.List<String> all)",
                        "return groups.getOrDefault(key, new java.util.ArrayList<>(all));",
                        "return groups.containsKey(key) ? groups.get(key) : new java.util.ArrayList<>(all);"),
                RuleExample.method(1299, "java.util.Map<Integer,Integer> counts(java.util.List<String> items)",
                        "return items.stream().collect(java.util.stream.Collectors.groupingBy(String::length, java.util.stream.Collectors.collectingAndThen(java.util.stream.Collectors.toList(), java.util.List::size)));",
                        "return items.stream().collect(java.util.stream.Collectors.groupingBy(String::length, java.util.stream.Collectors.summingInt(item -> 1)));"),
                RuleExample.method(1300, "int sum(java.util.concurrent.ConcurrentLinkedQueue<String> items)",
                        "int total = 0; for (int i = 0; i < items.size(); i++) { total += i; } return total;",
                        "int total = 0; int size = items.size(); for (int i = 0; i < size; i++) { total += i; } return total;"),
                RuleExample.method(1301, "java.util.List<String> copy(java.util.Map<String, String> values)",
                        "java.util.Map<String, String> cache = new java.util.LinkedHashMap<>(16, 0.75f, true); cache.putAll(values); java.util.List<String> out = new java.util.ArrayList<>(); for (String id : cache.keySet()) { out.add(cache.get(id)); } return out;",
                        "java.util.Map<String, String> cache = new java.util.LinkedHashMap<>(16, 0.75f, true); cache.putAll(values); return new java.util.ArrayList<>(cache.values());"),
                RuleExample.method(1302, "long matches(java.util.List<String> rows, String prefix)",
                        "return rows.stream().filter(row -> row.startsWith(prefix.toLowerCase(java.util.Locale.ROOT))).count();",
                        "if (rows.isEmpty()) { return 0; } String expected = prefix.toLowerCase(java.util.Locale.ROOT); return rows.stream().filter(row -> row.startsWith(expected)).count();"),
                RuleExample.method(1303, "java.util.List<String> defaults(java.util.List<String> chosen, java.util.List<String> all)",
                        "return java.util.Objects.requireNonNullElse(chosen, new java.util.ArrayList<>(all));",
                        "return java.util.Objects.requireNonNullElseGet(chosen, () -> new java.util.ArrayList<>(all));"),
                RuleExample.method(1305, "long total(OrderRepository orderRepository)",
                        "return orderRepository.findAllByActive(true).stream().mapToLong(Order::amount).sum();",
                        "return orderRepository.sumAmountByActive(true);"),
                RuleExample.method(1306, "java.util.List<Long> orders(org.springframework.jdbc.core.JdbcTemplate jdbc)",
                        "return jdbc.queryForList(\"select id from orders\", Long.class);",
                        "return jdbc.queryForList(\"select id from orders order by id limit 100\", Long.class);"),
                RuleExample.method(1307, "int price(java.util.Map<String, Integer> values, String code)",
                        "return values.get(code) == null ? 0 : values.get(code);",
                        "Integer value = values.get(code); return value == null ? 0 : value;"),
                RuleExample.method(1308, "String join(java.util.List<String> parts)",
                        "StringBuilder out = new StringBuilder(); String text = \"\"; for (String part : parts) { out.append(part); text = out.toString(); } return text;",
                        "StringBuilder out = new StringBuilder(); for (String part : parts) { out.append(part); } return out.toString();"),
                RuleExample.method(1309, "int checksum(String text)",
                        "int count = 0; while (!text.isEmpty()) { count += text.charAt(0); text = text.substring(1); } return count;",
                        "int count = 0; for (int i = 0; i < text.length(); i++) { count += text.charAt(i); } return count;"));
    }
}
