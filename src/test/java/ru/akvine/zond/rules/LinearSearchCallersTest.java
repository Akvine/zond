package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.LinearSearchInsteadOfMapRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class LinearSearchCallersTest {
    private static final Map<String, String> PROJECT = Map.of(
            "Report.java", """
                    class Report {
                        private final Registry registry;
                        public void fill(List<Order> orders, List<Customer> customers) {
                            for (Order order : orders) {
                                order.setCustomer(registry.resolve(customers, order));
                            }
                            orders.forEach(order -> order.setCustomer(registry.byId(order.id(), customers)));
                        }
                    }
                    """,
            "Registry.java", """
                    class Registry {
                        public Customer resolve(List<Customer> rows, Order order) {
                            return byId(order.id(), rows);
                        }
                        public Customer byId(long id, List<Customer> records) {
                            return records.stream().filter(row -> row.id() == id).findFirst().orElseThrow();
                        }
                    }
                    """);

    @Test
    public void followsReorderedArgumentsAcrossFilesAndKeepsTheWholePath() {
        List<Violation> findings = RuleTests.checkProject(new LinearSearchInsteadOfMapRule(), PROJECT);

        assertThat(findings).extracting(Violation::file).containsOnly(Path.of("Report.java"));
        assertThat(findings).extracting(Violation::line).containsExactly(5, 7);
        assertThat(findings.getFirst().message()).contains("resolve", "byId", "O(N×M)", "Map");
        FindingEvidence evidence = findings.getFirst().evidence();
        assertThat(evidence.kind()).isEqualTo(FindingEvidence.Kind.CALL_CHAIN);
        assertThat(evidence.origins()).containsExactly(
                new FindingEvidence.Origin(Path.of("Registry.java"), 3),
                new FindingEvidence.Origin(Path.of("Registry.java"), 6));
    }

    @Test
    public void mergesFallbacksAtOneCallButKeepsIndependentSelectorsAndCallSites() {
        List<Violation> findings = RuleTests.check(new LinearSearchInsteadOfMapRule(), """
                class Report {
                    public Customer resolve(List<Customer> rows, String code) {
                        Optional<Customer> direct = rows.stream().filter(row -> row.code().equals(code)).findFirst();
                        if (direct.isPresent()) {
                            return direct.get();
                        }
                        String previous = code.substring(1);
                        log(rows.stream().filter(other -> other.code().equals(previous)).findAny());
                        return rows.stream().filter(row -> row.name().equals(code)).findFirst().orElseThrow();
                    }
                    public void build(List<String> codes, List<Customer> buyers) {
                        for (String code : codes) {
                            log(resolve(buyers, code), resolve(buyers, code));
                        }
                    }
                }
                """);
        assertThat(findings).hasSize(4);
        assertThat(findings.stream().map(finding -> finding.evidence().column()).distinct().toList()).hasSize(2);
        assertThat(findings).filteredOn(finding -> finding.message().contains(".code()")).hasSize(2)
                .allSatisfy(finding -> {
                    assertThat(finding.message()).contains("'buyers'");
                    assertThat(finding.evidence().origins()).extracting(FindingEvidence.Origin::line).containsExactly(3, 8);
                });
    }

    @Test
    public void followsObjectOwnerThroughDelegatesAndMarksFreshStorageAsUncertain() {
        List<Violation> findings = RuleTests.check(new LinearSearchInsteadOfMapRule(), """
                class Catalog {
                    private final List<Row> rows = new ArrayList<>();
                    public boolean has(long code) {
                        return rows.stream().anyMatch(row -> row.id == code);
                    }
                }
                class Service {
                    private final Catalog catalog;
                    private final Catalog backup;
                    public boolean check(long code) {
                        return this.catalog.has(code) || this.backup.has(code);
                    }
                }
                class Report {
                    public void run(List<Long> codes, Service service) {
                        Catalog fresh = new Catalog();
                        for (Long code : codes) {
                            log(service.check(code));
                            log(fresh.has(code));
                        }
                    }
                }
                """);
        assertThat(findings).extracting(Violation::line).containsExactly(18, 18, 19);
        assertThat(findings.getFirst().message()).contains("'service.catalog.rows'");
        assertThat(findings.get(1).message()).contains("'service.backup.rows'");
        assertThat(findings.getLast().message()).contains("'fresh.rows'");
        assertThat(findings.getLast().confidence()).isEqualTo(Confidence.SUSPICION);
    }

    @Test
    public void recursiveTraversalCanRescanAGrowingListEvenWithOnlyTwoNeighbors() {
        List<Violation> findings = RuleTests.check(new LinearSearchInsteadOfMapRule(), """
                class Walk {
                    public List<Node> visit(Node node, List<Node> visited) {
                        visited.add(node);
                        for (int step : List.of(-1, 1)) {
                            int row = node.row + step;
                            int column = node.column + step;
                            Optional<Node> known = visited.stream()
                                    .filter(item -> item.row == row && item.column == column).findFirst();
                            if (known.isEmpty()) {
                                visited = visit(neighbor(node, step), visited);
                            }
                        }
                        return visited;
                    }
                }
                """);
        assertThat(findings).singleElement().satisfies(finding -> {
            assertThat(finding.line()).isEqualTo(7);
            assertThat(finding.message()).contains("item.row", "item.column", "составных ключей", "O(N²)");
            assertThat(finding.evidence().origins()).extracting(FindingEvidence.Origin::line).containsExactly(10);
        });
    }

    @Test
    public void replacementClearingAndPassingADifferentListDoNotProveAccumulation() {
        assertThat(RuleTests.lines(new LinearSearchInsteadOfMapRule(), """
                class Walk {
                    public List<Node> replace(Node node, List<Node> visited) {
                        visited.add(node);
                        if (!visited.stream().anyMatch(item -> item.id == node.parentId)) {
                            visited = replace(node.parent, visited);
                        }
                        return new ArrayList<>();
                    }
                    public void clear(Node node, List<Node> visited) {
                        visited.clear();
                        visited.add(node);
                        if (!visited.stream().anyMatch(item -> item.id == node.parentId)) {
                            clear(node.parent, visited);
                        }
                    }
                    public void local(Node node, List<Node> visited) {
                        visited.add(node);
                        if (!visited.stream().anyMatch(item -> item.id == node.parentId)) {
                            local(node.parent, new ArrayList<>());
                        }
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void configurableDepthLimitsOnlyInterproceduralSearch() {
        LinearSearchInsteadOfMapRule rule = new LinearSearchInsteadOfMapRule();
        rule.setSettings(RuleSettings.of(Map.of("jr-362.max-call-depth", "1")));
        assertThat(RuleTests.checkProject(rule, PROJECT)).extracting(Violation::line).containsExactly(7);
        rule.setSettings(RuleSettings.of(Map.of("jr-362.max-call-depth", "0")));
        assertThat(RuleTests.checkProject(rule, PROJECT)).isEmpty();
        assertThat(RuleTests.lines(rule, """
                class Report {
                    public void build(List<Customer> customers, List<Order> orders) {
                        for (Order order : orders) {
                            log(customers.stream().anyMatch(customer -> customer.id == order.id));
                        }
                    }
                }
                """)).containsExactly(4);
    }

    @Test
    public void reportsSpecificCallsInsteadOfAnExtraSuspicionAtTheFieldLookup() {
        List<Violation> findings = RuleTests.check(new LinearSearchInsteadOfMapRule(), """
                class Registry {
                    private final Customer[] customers;
                    public Customer byId(long id) {
                        for (int i = 0; i < customers.length; ++i) {
                            if (customers[i].id == id) {
                                return customers[i];
                            }
                        }
                        return null;
                    }
                    public void fill(List<Order> orders, List<Registry> registries) {
                        for (Order order : orders) {
                            order.setCustomer(this.byId(order.id()));
                        }
                        for (Registry registry : registries) {
                            log(registry.byId(registry.ownerId()));
                        }
                    }
                }
                """);
        assertThat(findings).extracting(Violation::line).containsExactly(13);
        assertThat(findings.getFirst().confidenceOrDefault()).isEqualTo(Confidence.PROBABLE);
    }

    @Test
    public void rejectsChangingOrFixedSourcesConstantKeysAndSingleCalls() {
        assertThat(RuleTests.lines(new LinearSearchInsteadOfMapRule(), """
                class Report {
                    public boolean contains(List<Customer> rows, long id) {
                        for (Customer row : rows) {
                            if (row.id == id) {
                                return true;
                            }
                        }
                        return false;
                    }
                    public boolean fill(List<Order> orders, List<Customer> customers) {
                        List<Customer> fixed = List.of(first(), second());
                        for (Order order : orders) {
                            List<Customer> local = order.customers();
                            log(contains(local, order.id()));
                            log(contains(order.customers(), order.id()));
                            log(contains(customers, 123));
                            long defaultId = 123;
                            log(contains(customers, defaultId));
                            log(contains(fixed, order.id()));
                            Runnable deferred = () -> log(contains(customers, order.id()));
                        }
                        orders.stream().map(order -> contains(customers, order.id()));
                        for (Order order : orders) {
                            return contains(customers, order.id());
                        }
                        return false;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void followsStableAliasesAndDropsOverwrittenKeys() {
        assertThat(RuleTests.lines(new LinearSearchInsteadOfMapRule(), """
                class Report {
                    public boolean matches(List<Customer> customers, Order order) {
                        long id = order.id();
                        List<Customer> rows = customers;
                        return rows.stream().anyMatch(row -> row.id == id);
                    }
                    public boolean fixed(List<Customer> customers, Order order) {
                        long id = order.id();
                        id = 0;
                        for (Customer customer : customers) {
                            if (customer.id == id) {
                                return true;
                            }
                        }
                        return false;
                    }
                    public void build(List<Order> orders, List<Customer> customers) {
                        for (Order order : orders) {
                            List<Customer> same = customers;
                            log(matches(same, order));
                            log(fixed(same, order));
                        }
                    }
                }
                """)).containsExactly(20);
    }

    @Test
    public void keepsSeparateBindingsForTheSameRecursiveWrapper() {
        assertThat(RuleTests.lines(new LinearSearchInsteadOfMapRule(), """
                class Report {
                    public List<Customer> find(List<Customer> rows, long id) {
                        return rows.stream().filter(row -> row.id == id).toList();
                    }
                    public void delegate(List<Customer> first, List<Customer> second, long id) {
                        log(find(first, id));
                        log(find(second, id));
                        if (retry()) {
                            delegate(first, second, id);
                        }
                    }
                    public void fill(List<Order> orders, List<Customer> customers) {
                        for (Order order : orders) {
                            delegate(order.customers(), customers, order.id());
                        }
                    }
                }
                """)).containsExactly(14);
    }

    @Test
    public void returnedStreamAndOverloadedMapLookupDoNotTriggerARepeatedScan() {
        assertThat(RuleTests.lines(new LinearSearchInsteadOfMapRule(), """
                class Report {
                    public Customer get(List<Customer> rows, Long id) {
                        return rows.stream().filter(row -> row.id.equals(id)).findFirst().orElseThrow();
                    }
                    public Customer get(Map<Long, Customer> index, Long id) {
                        return index.get(id);
                    }
                    public Stream<Customer> later(List<Customer> rows, Long id) {
                        return rows.stream().filter(row -> row.id.equals(id));
                    }
                    public void fill(List<Long> ids, List<Customer> rows, Map<Long, Customer> index) {
                        for (Long id : ids) {
                            log(get(index, id));
                            open(later(rows, id));
                        }
                    }
                }
                """)).isEmpty();
    }
}
