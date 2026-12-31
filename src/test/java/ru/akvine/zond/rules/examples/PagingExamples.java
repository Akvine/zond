package ru.akvine.zond.rules.examples;

import java.util.List;

public final class PagingExamples {
    private PagingExamples() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                RuleExample.method(1310, "Pageable list(int page, int size)",
                        "return PageRequest.of(size, page);",
                        "return PageRequest.of(page, size);"),
                RuleExample.method(1311, "Pageable list()",
                        "return PageRequest.of(0, 0);",
                        "return PageRequest.of(0, 50);"),
                RuleExample.change(1313,
                        "import org.springframework.data.jpa.domain.Specification;\nimport org.springframework.data.jpa.repository.*;\ninterface AccountRepository extends JpaRepository<Account,Long>, JpaSpecificationExecutor<Account> {}\nclass Service {\n    public long total(AccountRepository accounts) {\n        Specification<Account> spec = (root, query, cb) -> {\n            root.fetch(\"groups\");\n            return cb.conjunction();\n        };\n        return accounts.count(spec);\n    }\n}",
                        "root.fetch", "root.join"));
    }
}
