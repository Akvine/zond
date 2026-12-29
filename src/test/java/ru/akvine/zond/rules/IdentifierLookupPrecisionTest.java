package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IdentifierLookupRule;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

public class IdentifierLookupPrecisionTest {
    private final IdentifierLookupRule rule = new IdentifierLookupRule();

    public record Payment(UUID orderId, UUID invoiceId) {
    }

    @Test
    public void aSharedJavaTypeDoesNotMakeIdentifiersInterchangeable() {
        Payment payment = new Payment(new UUID(0, 7), new UUID(0, 8));
        List<UUID> orderIds = List.of(payment.orderId());
        assertThat(orderIds.contains(payment.orderId())).isTrue();
        assertThat(orderIds.contains(payment.invoiceId())).isFalse();
        String code = """
                import java.util.*;
                record Payment(UUID orderId, UUID invoiceId) {}
                class Filter {
                    public List<Payment> findByOrderIds(List<Payment> rows, List<UUID> orderIds) {
                        return rows.stream()
                                .filter(p -> orderIds.contains(p.invoiceId()))
                                .toList();
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(rule, code);
        assertThat(findings).extracting(Violation::line).containsExactly(6);
        assertThat(findings.getFirst().confidence()).isEqualTo(Confidence.PROBABLE);
        assertThat(findings.getFirst().message()).contains("invoiceId", "orderId", "Payment");
        assertThat(findings.getFirst().steps()).isEmpty();
        assertThat(RuleTests.check(rule, code.replace("p.invoiceId()", "p.orderId()"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "invoiceIds.contains(row.orderId())", "byInvoiceId.containsKey(row.orderId())",
            "byInvoiceId.get(row.orderId()) != null", "byInvoiceId.getOrDefault(row.orderId(), 1) > 0",
            "invoiceId.equals(row.orderId())", "row.orderId().equals(invoiceId)",
            "Objects.equals(invoiceId, row.orderId())", "java.util.Objects.equals(row.orderId(), invoiceId)"
    })
    public void comparesAlternativesOfTheSameRecord(String condition) {
        String code = """
                import java.util.*;
                record Payment(Long orderId, Long invoiceId) {}
                class Filter {
                    public boolean findByInvoiceId(Payment row, Set<Long> invoiceIds, Long invoiceId,
                                                   Map<Long,Integer> byInvoiceId) {
                        return %s;
                    }
                }
                """.formatted(condition);
        assertThat(RuleTests.lines(rule, code)).containsExactly(6);
        assertThat(RuleTests.check(rule, code.replace("row.orderId()", "row.invoiceId()"))).isEmpty();
    }

    @Test
    public void resolvesImportedDtoItsInheritedFieldsAndAliasesWithAPath() {
        Map<String, String> sources = Map.of(
                "other/Brief.java", "package other; public class Brief { public String rowId; }",
                "model/Base.java", "package model; public class Base { protected Long regionId; }",
                "model/Brief.java", """
                        package model;
                        @lombok.Data
                        public class Brief extends Base { private Long marketId; }
                        """,
                "web/Selection.java", """
                        package web;
                        import java.util.*;
                        import model.Brief;
                        class Selection {
                            public boolean accepts(Brief row, List<Long> regionIds) {
                                Collection<Long> scope = regionIds;
                                Long current = row.getMarketId();
                                return scope.contains(current);
                            }
                        }
                        """);
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        List<Violation> findings = RuleTests.checkProject(rule, sources);
        assertThat(findings).extracting(Violation::line).containsExactly(8);
        assertThat(findings.getFirst().confidence()).isEqualTo(Confidence.SUSPICION);
        assertThat(findings.getFirst().steps()).extracting(Violation.Step::line).containsExactly(5, 7, 8);
    }

    @Test
    public void requiresCompatibleMembersAndAContractForScalarEquality() {
        String code = """
                import java.util.*;
                record Summary(Long primaryId, Integer branchId, Long ownerId, Long affiliateId) {}
                class Filter {
                    public boolean permitted(Summary row, Long primaryId, Set<Long> primaryIds,
                                             Set<Long> clientIds, Set<Long> selectedIds) {
                        return primaryId.equals(row.ownerId())
                            && primaryIds.contains(row.branchId())
                            && clientIds.contains(row.ownerId())
                            && selectedIds.contains(row.affiliateId());
                    }
                }
                """;
        assertThat(RuleTests.check(rule, code)).isEmpty();
    }

    @Test
    public void ignoresAliasesCustomContainersReassignmentAndDeadBranches() {
        String code = """
                import java.util.*;
                record Owner(Long clientId, Long shopId) {
                    public Long getOwnerId() { return clientId; }
                }
                class Selection {
                    public static class Custom { public boolean contains(Long value) { return true; } }
                    public boolean test(Owner row, Custom shopIds, List<Long> clientIds, List<Long> other) {
                        if (false) { return clientIds.contains(row.shopId()); }
                        if (clientIds.contains(row.getOwnerId())) { return true; }
                        List<Long> ownerIds = clientIds;
                        ownerIds = other;
                        return shopIds.contains(row.clientId()) || ownerIds.contains(row.shopId());
                    }
                }
                """;
        assertThat(RuleTests.check(rule, code)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "List<Long> keys = rows.stream().map(Row::bookId).toList()",
            "List<Long> keys = rows.stream().map(row -> row.bookId()).distinct().toList()",
            "List<Long> keys = new ArrayList<>(); for (Row row : rows) { keys.add(row.bookId()); }",
            "List<Long> keys = new ArrayList<>(); List<Long> other = keys; other.add(query.bookId())",
            "Set<Long> keys = Set.copyOf(rows.stream().map(Row::bookId).toList())",
            "Set<Long> keys = new HashSet<>(rows.stream().map(Row::bookId).toList())"
    })
    public void usesTheProjectedPropertyEvenWhenTheNameIsUninformative(String index) {
        String code = """
                import java.util.*;
                record Row(Long bookId, Long authorId) {}
                class Lookup {
                    public boolean includes(List<Row> rows, Row query) {
                        %s;
                        return keys.contains(query.authorId());
                    }
                }
                """.formatted(index);
        assertThat(RuleTests.lines(rule, code)).containsExactly(6);
        assertThat(RuleTests.check(rule, code.replace("keys.contains(query.authorId())",
                "keys.contains(query.bookId())"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Map<Long,Row> byAuthorId = rows.stream().collect(Collectors.toMap(Row::bookId, row -> row))",
            "Map<Long,List<Row>> byAuthorId = rows.stream().collect(Collectors.groupingBy(row -> row.bookId()))",
            "Map<Long,Row> byAuthorId = new HashMap<>(); byAuthorId.put(query.bookId(), query)",
            "Map<Long,Row> byAuthorId = Map.of(query.bookId(), query)"
    })
    public void indexConstructionOutweighsAMisleadingName(String index) {
        String code = """
                import java.util.*;
                import java.util.stream.*;
                record Row(Long bookId, Long authorId) {}
                class Lookup {
                    public boolean includes(List<Row> rows, Row query) {
                        %s;
                        return byAuthorId.containsKey(query.authorId());
                    }
                }
                """.formatted(index);
        List<Violation> findings = RuleTests.check(rule, code);
        assertThat(findings).extracting(Violation::line).containsExactly(7);
        assertThat(findings.getFirst().confidence()).isEqualTo(Confidence.PROBABLE);
        assertThat(RuleTests.check(rule, code.replace("containsKey(query.authorId())",
                "containsKey(query.bookId())"))).isEmpty();
    }

    @Test
    public void dropsEvidenceForMixedKeysExternalWritesAndDifferentOwnerTypes() {
        String code = """
                import java.util.*;
                record Row(Long bookId, Long authorId) {}
                record Other(Long bookId, Long authorId) {}
                class Lookup {
                    public void patch(List<Long> input) {}
                    public boolean test(Row query, Other other) {
                        List<Long> bookIds = new ArrayList<>();
                        bookIds.add(query.bookId());
                        List<Long> alias = bookIds;
                        alias.add(query.authorId());
                        List<Long> values = new ArrayList<>();
                        values.add(query.bookId());
                        patch(values);
                        Set<Long> selected = Set.of(other.bookId());
                        return bookIds.contains(query.authorId()) || values.contains(query.authorId())
                                || selected.contains(query.authorId());
                    }
                }
                """;
        assertThat(RuleTests.check(rule, code)).isEmpty();
    }
}
