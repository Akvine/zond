package ru.akvine.zond.rules.examples;

import java.util.List;

public final class RepositoryContracts {
    private RepositoryContracts() {
    }

    public static List<RuleExample> cases() {
        String example = """
                import org.springframework.data.domain.*;
                import org.springframework.data.jpa.repository.JpaRepository;
                interface Orders extends JpaRepository<Order, Long> {
                    Page<Order> findByStatus(String status, Pageable page, Sort sort);
                }
                """;
        return List.of(RuleExample.pair(1286, example, example.replace(", Sort sort", "")));
    }
}
