package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.streams.ToMapWithoutMergeRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class StreamKeyPrecisionTest {
    private final ToMapWithoutMergeRule rule = new ToMapWithoutMergeRule();

    @Test
    public void preservesAnIdentityKeyOnlyWhileTheInputIsDistinct() {
        assertThat(RuleTests.lines(rule, """
                class Maps {
                    public void build(Set<String> ids, List<String> names, List<Entry> rows, Map<Object, Entry> table) {
                        ids.stream().filter(this::keep).collect(toMap(id -> id, this::read));
                        names.stream().distinct().collect(toMap(Function.identity(), this::read));
                        table.entrySet().stream().collect(toMap(row -> (String) row.getKey(), Entry::getValue));
                        table.keySet().stream().collect(toMap(Function.identity(), this::read));
                        rows.stream().collect(toMap(Entry::getKey, Entry::getValue));
                        ids.stream().map(String::toLowerCase).collect(toMap(id -> id, this::read));
                        table.entrySet().stream().collect(toMap(row -> (int) row.getKey(), Entry::getValue));
                        table.entrySet().stream().collect(toMap(row -> other.getKey(), Entry::getValue));
                        names.stream().collect(toMap(name -> name, this::read));
                        names.stream().distinct().map(String::trim).collect(toMap(Function.identity(), this::read));
                    }
                }
                """)).containsExactly(7, 8, 9, 10, 11, 12);
    }

    @Test
    public void uniqueIndexRequiresAnEqualityOnEveryOtherNonNullablePart() {
        String table = "create table codes (id bigint primary key, org bigint not null, code integer not null);";
        String unique = "create unique index uq on codes(org, code);";
        String query = "from Code c where c.org = :org";
        assertThat(indexed(table + unique, query, "return code;")).isEmpty();
        assertThat(indexed(table, query, "return code;")).hasSize(1);
        assertThat(indexed(table + unique, "from Code c where c.org > :org", "return code;")).hasSize(1);
        assertThat(indexed(table + unique, "select c from Code c join c.tags t where c.org = :org", "return code;"))
                .hasSize(1);
        assertThat(indexed(table + unique, query, "return code % 5;")).hasSize(1);
        assertThat(indexed(table.replace("integer not null", "integer") + unique, query, "return code;")).hasSize(1);
        assertThat(indexed(table + unique.replace(";", " where org > 0;"), query, "return code;")).hasSize(1);
        assertThat(indexed(table + unique + "drop index uq;", query, "return code;")).hasSize(1);
    }

    private List<Violation> indexed(String ddl, String query, String getter) {
        Map<String, String> files = Map.of(
                "Code.java", """
                        @Entity @Table(name = "codes") class Code {
                            @Id long id;
                            @Column(name = "org") long org;
                            @Column(name = "code") int code;
                            public int getCode() { %s }
                        }
                        """.formatted(getter),
                "Store.java", """
                        interface Store extends CrudRepository<Code, Long> {
                            @Query("%s") List<Code> byOrg(long org);
                        }
                        """.formatted(query),
                "Service.java", """
                        class Service {
                            Store repo;
                            public Map<Integer, Code> active(long org) {
                                return repo.byOrg(org).stream().collect(Collectors.toMap(Code::getCode, Function.identity()));
                            }
                        }
                        """);
        TextFile migration = new TextFile(Path.of("db/migration/V1__init.sql"), List.of(ddl), TextFileType.SQL);
        return rule.checkContext(new ScanContext(Path.of("."), RuleTests.project(files), List.of(), List.of(migration)));
    }

    @Test
    public void simpleJpaIdentityIsDifferentFromAPartialOrExternalIdentifier() {
        Map<String, String> files = Map.of(
                "Base.java", """
                        @MappedSuperclass class Base {
                            @Id UUID id;
                            public UUID getId() { return this.id; }
                        }
                        """,
                "Customer.java", "@Entity class Customer extends Base {}",
                "Remote.java", "@Store(name = \"remote\") @JmixEntity class Remote extends Base {}",
                "Part.java", "@Entity class Part extends Base { @Id String tag; }",
                "Lookup.java", """
                        class Lookup {
                            DataManager manager;
                            public void load() {
                                manager.load(Customer.class).all().list().stream().collect(toMap(Customer::getId, x -> x));
                                manager.load(Remote.class).all().list().stream().collect(toMap(Remote::getId, x -> x));
                                manager.load(Part.class).all().list().stream().collect(toMap(Part::getId, x -> x));
                            }
                        }
                        """);
        ScanContext context = new ScanContext(Path.of("."), RuleTests.project(files), List.of(), List.of());
        assertThat(rule.checkContext(context)).extracting(Violation::line).containsExactly(5, 6);
    }

    @Test
    public void locallyGeneratedKeysMustReachTheFieldUnchanged() {
        String code = """
                class Loader {
                    public void index(List<String> rows) {
                        AtomicInteger next = new AtomicInteger(0);
                        List<Item> items = rows.stream().map(r -> Factory.item(r, next.incrementAndGet())).toList();
                        items.stream().collect(toMap(Item::getId, x -> x));
                    }
                }
                """;
        assertThat(sequential(code, "number")).isEmpty();
        assertThat(sequential(code, "number % 10")).hasSize(1);
        assertThat(sequential(code.replace("incrementAndGet", "get"), "number")).hasSize(1);
        assertThat(sequential(code.replace("items.stream()", "items.add(extra); items.stream()"), "number")).hasSize(1);
        assertThat(sequential(code.replace("List<Item> items", "allowReset(next); List<Item> items"), "number"))
                .hasSize(1);
    }

    private List<Violation> sequential(String code, String value) {
        Map<String, String> files = Map.of(
                "Item.java", """
                        class Item {
                            private int id;
                            public int getId() { return id; }
                            public void setId(int id) { this.id = id; }
                        }
                        """,
                "Factory.java", """
                        class Factory {
                            public static Item item(String name, int number) {
                                Item record = new Item();
                                record.setId(%s);
                                return record;
                            }
                        }
                        """.formatted(value),
                "Loader.java", code);
        return rule.checkContext(new ScanContext(Path.of("."), RuleTests.project(files), List.of(), List.of()));
    }
}
