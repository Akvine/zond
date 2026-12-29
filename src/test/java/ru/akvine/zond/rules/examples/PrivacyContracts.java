package ru.akvine.zond.rules.examples;

import java.util.List;

public final class PrivacyContracts {
    private PrivacyContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                RuleExample.file(1280, "src/main/resources/application.properties",
                        "client.endpoint=https://integration:fictional45!@service.invalid/api",
                        "client.endpoint=https://service.invalid/api"),
                RuleExample.file(1281, "src/main/resources/db/migration/V2__accounts.sql",
                        "INSERT INTO users (id, password) VALUES (10, 'training!47');",
                        "INSERT INTO users (id, password) VALUES (10, NULL);"),
                RuleExample.pair(1282, "class Notices { String recipient = \"training.recipient@shop.internal\"; }",
                        "class Notices { String recipient = \"training.recipient@example.org\"; }"),
                RuleExample.file(1283, "src/main/resources/application.properties",
                        "billing.phone=+1 (202) 555-0148", "billing.order-id=12025550148"),
                RuleExample.pair(1284,
                        "class Demo { public void run(String email) { log.info(\"{}\", email); } }",
                        "class Demo { public void run(String email) { log.info(\"{}\", email.isEmpty()); } }"),
                RuleExample.pair(1285,
                        "class Demo { public void run(String password) { throw new IllegalStateException(password); } }",
                        "class Demo { public void run(String password) { throw new IllegalStateException(\"Denied\"); } }"));
    }
}
