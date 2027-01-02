package ru.akvine.zond.rules.examples;

import java.util.List;
import java.util.Map;

public final class DataCostExamples {
    private DataCostExamples() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                databasePlan(),
                libraryApi(),
                RuleExample.method(1316, "void send(java.io.InputStream input) throws Exception",
                        """
                        byte[] bytes = input.readAllBytes();
                        byte[] copy = bytes.clone();
                        sendBoth(bytes, copy);
                        """,
                        """
                        byte[] bytes = input.readAllBytes();
                        sendBoth(bytes, bytes);
                        """),
                RuleExample.method(1314, "int size(String input, int[] rows)",
                        """
                        int bytes = 0;
                        for (int id : rows) { bytes += java.util.Base64.getDecoder().decode(input).length; }
                        return bytes;
                        """,
                        """
                        if (rows.length == 0) { return 0; }
                        int width = java.util.Base64.getDecoder().decode(input).length;
                        return rows.length * width;
                        """));
    }

    public static RuleExample libraryApi() {
        String client = "package shop; import ext.Endpoint; @Endpoint(timeout = 30) class Example {}";
        String file = "src/main/java/shop/Example.java";
        String library = "library/ext/Endpoint.java";
        String api = "package ext; public @interface Endpoint { int delay(); }";
        return new RuleExample(1317, Map.of(file, client, library, api),
                Map.of(file, client, library, api.replace("delay", "timeout")));
    }

    public static RuleExample databasePlan() {
        String sql = "select id from orders where state = ?";
        String measured = """
                {"zondQueryPlans":"postgresql/1", "queries":[{"file":"read.sql",
                "sha256":"fb9ec229f136337f8910d87f4ef20fa1a3e1dac6ee856d8d2e35ee76b2412b09",
                "plan":[{"Plan":{"Node Type":"Seq Scan", "Actual Rows":1, "Actual Loops":1,
                                  "Rows Removed by Filter":327000}}]}]}
                """;
        return new RuleExample(1315, Map.of("read.sql", sql, "plans.json", measured),
                Map.of("read.sql", sql, "plans.json", measured.replace("327000", "5")));
    }
}
