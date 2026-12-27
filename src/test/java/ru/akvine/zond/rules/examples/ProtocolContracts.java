package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;
import java.util.Map;

public final class ProtocolContracts {
    private ProtocolContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(917,
                        "src/main/proto/ledger.proto",
                        "syntax = \"proto3\"; message Balance { int64 cents = 19000; }",
                        "syntax = \"proto3\"; message Balance { int64 cents = 1; }"),
                file(918,
                        "src/main/proto/report.proto",
                        "message Report { optional string id = 1; oneof data { bytes values = 1; } }",
                        "message Report { optional string id = 1; oneof data { bytes values = 2; } }"),
                file(919,
                        "src/main/proto/account.proto",
                        "message Account { reserved 3 to 8; optional string country = 5; }",
                        "message Account { reserved 3 to 8; optional string country = 9; }"),
                file(920,
                        "src/main/proto/status.proto",
                        "syntax = \"proto3\"; enum Status { READY = 2; }",
                        "syntax = \"proto3\"; enum Status { UNSPECIFIED = 0; READY = 2; }"),
                new RuleExample(921,
                        Map.of("ancestor/src/main/proto/account.proto", """
                        syntax = "proto3";
                        package demo;
                        message Account { string id = 1; int64 cents = 2; }
                        """, "src/main/proto/account.proto", """
                        syntax = "proto3";
                        package demo;
                        message Account { string id = 1; }
                        """),
                        Map.of("ancestor/src/main/proto/account.proto", """
                        syntax = "proto3";
                        package demo;
                        message Account { string id = 1; int64 cents = 2; }
                        """, "src/main/proto/account.proto", """
                        syntax = "proto3";
                        package demo;
                        message Account { string id = 1; reserved 2; reserved "cents"; }
                        """)),
                new RuleExample(922,
                        Map.of("ancestor/src/main/proto/account.proto", """
                        syntax = "proto3";
                        package demo;
                        message Account { string id = 1; int64 cents = 2; }
                        """, "src/main/proto/account.proto", """
                        syntax = "proto3";
                        package demo;
                        message Account { string id = 1; int64 cents = 4; }
                        """),
                        Map.of("ancestor/src/main/proto/account.proto", """
                        syntax = "proto3";
                        package demo;
                        message Account { string id = 1; int64 cents = 2; }
                        """, "src/main/proto/account.proto", """
                        syntax = "proto3";
                        package demo;
                        message Account { string id = 1; int64 cents = 2; }
                        """)),
                new RuleExample(923,
                        Map.of("ancestor/src/main/proto/account.proto", """
                        syntax = "proto3";
                        package demo;
                        message Account { string id = 1; int64 cents = 2; }
                        """, "src/main/proto/account.proto", """
                        syntax = "proto3";
                        package demo;
                        message Account { string id = 1; string cents = 2; }
                        """),
                        Map.of("ancestor/src/main/proto/account.proto", """
                        syntax = "proto3";
                        package demo;
                        message Account { string id = 1; int64 cents = 2; }
                        """, "src/main/proto/account.proto", """
                        syntax = "proto3";
                        package demo;
                        message Account { string id = 1; int64 cents = 2; }
                        """)),
                new RuleExample(933,
                        Map.of("ancestor/src/main/proto/quote.proto", """
                        syntax = "proto3";
                        package stock;
                        message Price { int64 cents = 1; }
                        """, "src/main/proto/quote.proto", """
                        syntax = "proto3";
                        package stock;
                        message Price { int32 cents = 1; }
                        """),
                        Map.of("ancestor/src/main/proto/quote.proto", """
                        syntax = "proto3";
                        package stock;
                        message Price { int64 cents = 1; }
                        """, "src/main/proto/quote.proto", """
                        syntax = "proto3";
                        package stock;
                        message Price { int64 cost = 1; }
                        """)),
                new RuleExample(934,
                        Map.of("ancestor/src/main/proto/quote.proto", """
                        syntax = "proto3";
                        package stock;
                        message Price { int32 vat = 1; int32 fees = 2; }
                        """, "src/main/proto/quote.proto", """
                        syntax = "proto3";
                        package stock;
                        message Price { oneof extra { int32 vat = 1; int32 fees = 2; } }
                        """),
                        Map.of("ancestor/src/main/proto/quote.proto", """
                        syntax = "proto3";
                        package stock;
                        message Price { int32 vat = 1; int32 fees = 2; }
                        """, "src/main/proto/quote.proto", """
                        syntax = "proto3";
                        package stock;
                        message Price { int32 vat = 1; oneof extra { int32 fees = 2; } }
                        """)),
                new RuleExample(935,
                        Map.of("ancestor/src/main/proto/quote.proto", """
                        syntax = "proto2";
                        package stock;
                        message Price { optional int32 cents = 1; }
                        """, "src/main/proto/quote.proto", """
                        syntax = "proto2";
                        package stock;
                        message Price { optional int32 cents = 1; required string iso = 2; }
                        """),
                        Map.of("ancestor/src/main/proto/quote.proto", """
                        syntax = "proto2";
                        package stock;
                        message Price { optional int32 cents = 1; }
                        """, "src/main/proto/quote.proto", """
                        syntax = "proto2";
                        package stock;
                        message Price { optional int32 cents = 1; optional string iso = 2; }
                        """)),
                new RuleExample(936,
                        Map.of("ancestor/src/main/proto/quote.proto", """
                        syntax = "proto3";
                        package stock;
                        message Price { optional int32 vat = 1; }
                        """, "src/main/proto/quote.proto", """
                        syntax = "proto3";
                        package stock;
                        message Price { int32 vat = 1; }
                        """),
                        Map.of("ancestor/src/main/proto/quote.proto", """
                        syntax = "proto3";
                        package stock;
                        message Price { optional int32 vat = 1; }
                        """, "src/main/proto/quote.proto", """
                        syntax = "proto3";
                        package stock;
                        message Price { optional int64 vat = 1; }
                        """)));
    }
}
