package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ClosedHibernateSessionRule;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule;
import ru.akvine.zond.rules.performance.RepeatedQueryAcrossCallsRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class OrmQueryExecutionPrecisionTest {
    public List<Integer> mapping(String hints, String query, ConfigFile... configuration) {
        String model = """
                @Entity class Order { @OneToMany %s List<Item> items; }
                interface OrderRepository extends JpaRepository<Order, Long> {
                    %s List<Order> findAll();
                }
                class Store {
                    OrderRepository orders;
                    void names() {
                        for (Order order : orders.findAll()) {
                            print(order.getItems().size());
                        }
                    }
                }
                """.formatted(hints, query);
        List<SourceFile> sources = RuleTests.project(Map.of("Store.java", model));
        ScanContext context = new ScanContext(Path.of("."), sources, List.of(configuration), List.of());
        return new LazyRelationInMappingRule().checkContext(context).stream().map(Violation::line).toList();
    }

    @Test
    public void onlyRootFetchJoinsAndRootGraphPathsPreloadTheCollection() {
        assertThat(mapping("", "@Query(\"select o from Order o left join fetch o.items\")")).isEmpty();
        assertThat(mapping("", "@EntityGraph(attributePaths=\"items.detail\")")).isEmpty();
        assertThat(mapping("", "@Query(\"select o from Order o join o.parent p join fetch p.items\")"))
                .containsExactly(9);
        assertThat(mapping("", "@Query(\"from Order o where o.name = 'join fetch o.items'\")")).containsExactly(9);
        assertThat(mapping("", "@EntityGraph(attributePaths=\"parent.items\")")).containsExactly(9);
    }

    @Test
    public void nestedFetchAliasesAndLocalReferencesFollowTheExactAssociation() {
        String program = """
                @Entity class Delivery { @ManyToOne(fetch=FetchType.LAZY) Account account; }
                @Entity class Invoice { @ManyToOne Delivery delivery; @ManyToOne Delivery other; }
                interface InvoiceRepository extends JpaRepository<Invoice, Long> {
                    %s List<Invoice> pending();
                }
                class Dispatch {
                    InvoiceRepository invoices;
                    public void send() {
                        List<Invoice> loaded = invoices.pending();
                        for (Invoice invoice : loaded) {
                            Delivery parcel = invoice.getDelivery();
                            run(() -> sendTo(parcel.getAccount().getAddress()));
                        }
                    }
                }
                """;
        String query = "@Query(\"from Invoice i join fetch i.delivery as d join fetch d.account\")";
        assertThat(reads(program.formatted(query))).isEmpty();
        assertThat(reads(program.formatted("@EntityGraph(attributePaths=\"delivery.account\")"))).isEmpty();
        assertThat(reads(program.formatted(query.replace(" join fetch d.account", "")))).containsExactly(12);
        assertThat(reads(program.formatted(query.replace("i.delivery", "i.other")))).containsExactly(12);
        assertThat(reads(program.formatted(query).replace("invoice.getDelivery()", "invoice.getOther()")))
                .containsExactly(12);
    }

    public List<Integer> reads(String code) {
        List<SourceFile> sources = RuleTests.project(Map.of("Dispatch.java", code));
        ScanContext context = new ScanContext(Path.of("."), sources, List.of(), List.of());
        return new LazyRelationInMappingRule().checkContext(context).stream().map(Violation::line).toList();
    }

    @Test
    public void selectAndSingleRowBatchesStillExecutePerEntity() {
        assertThat(mapping("@Fetch(FetchMode.SELECT)", "")).containsExactly(9);
        assertThat(mapping("@Fetch(FetchMode.SUBSELECT)", "")).isEmpty();
        assertThat(mapping("@BatchSize(size=1)", "")).containsExactly(9);
        assertThat(mapping("@BatchSize(size=16)", "")).isEmpty();
        ConfigProperty batch = new ConfigProperty("spring.jpa.properties.hibernate.default_batch_fetch_size", "20", 1);
        ConfigFile dev = new ConfigFile(Path.of("application-dev.properties"), List.of(batch));
        ConfigFile common = new ConfigFile(Path.of("application.properties"), List.of(batch));
        assertThat(mapping("", "", dev)).containsExactly(9);
        assertThat(mapping("", "", common)).isEmpty();
        assertThat(mapping("@BatchSize(size=1)", "", common)).containsExactly(9);
    }

    @Test
    public void typedSingleResultKeepsItsOwnFetchPlanAfterDetach() {
        String model = """
                @Entity class Order { @OneToMany List<Item> items; @OneToMany List<Event> events; }
                class Store {
                    void load(EntityManager em) {
                        Order order = em.createQuery("select o from Order o join fetch o.items where o.id=:id", Order.class)
                                .setParameter("id", 1).getSingleResult();
                        em.clear();
                        order.getItems().size();
                        order.getEvents().size();
                    }
                }
                """;
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(), model)).containsExactly(8);
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(), model.replace("o.items", "o.events")))
                .containsExactly(7);
    }

    public List<Integer> queries(String model) {
        return RuleTests.checkProject(new RepeatedQueryAcrossCallsRule(), Map.of("Store.java", model))
                .stream().map(Violation::line).toList();
    }

    @Test
    public void cacheableRequiresAProxyAndAnEnabledCacheCondition() {
        String model = """
                interface UserRepository extends JpaRepository<User, Long> { User findByEmail(String email); }
                @Service class Store {
                    @Autowired Store self;
                    UserRepository users;
                    @Cacheable("users") public User lookup(String email) { return users.findByEmail(email); }
                    public void direct(String email) {
                        lookup(email);
                        lookup(email);
                    }
                    public void proxied(String email) {
                        self.lookup(email);
                        self.lookup(email);
                    }
                }
                """;
        assertThat(queries(model)).containsExactly(8);
        assertThat(queries(model.replace("@Cacheable(\"users\")", "@Cacheable(condition=\"false\")")))
                .containsExactly(8, 12);
    }

    @Test
    public void firstLevelCacheAppliesToPrimaryKeyLookupsInsideTheSameTransactionOnly() {
        String model = """
                interface UserRepository extends JpaRepository<User, Long> { Optional<User> findById(long key); }
                @Service class Store {
                    UserRepository users;
                    EntityManager em;
                    public Optional<User> lookup(long key) { return users.findById(key); }
                    @Transactional public void read(long key) {
                        lookup(key);
                        lookup(key);
                    }
                }
                """;
        assertThat(queries(model)).isEmpty();
        assertThat(queries(model.replace("@Transactional ", ""))).containsExactly(8);
        assertThat(queries(model.replace("findById", "existsById").replace("Optional<User>", "boolean")))
                .containsExactly(8);
        assertThat(queries(model.replace("lookup(key);", "em.clear(); lookup(key);"))).containsExactly(8);
    }

    @Test
    public void anInsertDoesNotFetchAnUnassignedCollectionButAMergeMayDoSo() {
        String code = """
                @Entity class Invoice {
                    @Id @GeneratedValue Long id;
                    @OneToMany List<Item> items = new ArrayList<>();
                }
                interface Invoices extends JpaRepository<Invoice, Long> {}
                class View { public View(Invoice item) { count = item.getItems().size(); } }
                class Store {
                    Invoices invoices;
                    public void create(List<String> labels) {
                        for (String label : labels) {
                            Invoice row = new Invoice().setLabel(label);
                            Invoice saved = invoices.save(row);
                            accept(new View(saved));
                        }
                    }
                }
                """;
        assertThat(reads(code)).isEmpty();
        for (String change : List.of(code.replace(".setLabel(label)", ".setId(1L)"),
                code.replace("new Invoice().setLabel(label)", "invoices.load(label)"),
                code.replace("Invoice saved", "reset(row); Invoice saved"),
                code.replace("@GeneratedValue", ""), code.replace("Long id", "Long id = 1L"),
                code.replace("class Invoice {", "class Invoice implements Persistable<Long> {"))) {
            assertThat(reads(change)).as(change).containsExactly(13);
        }
    }

    @Test
    public void everyEntryMustBeFreshAndProxySettersKeepTheWarning() {
        String code = """
                @Entity class Entry {
                    @Id @GeneratedValue Long id;
                    @ManyToOne(fetch=FetchType.LAZY) Account account;
                }
                interface Entries extends JpaRepository<Entry, Long> {}
                class View { public View(Entry row) { name = row.getAccount().getName(); } }
                class Store {
                    Entries entries;
                    public void insert(List<Account> accounts) {
                        List<Entry> rows = new ArrayList<>();
                        for (Account account : accounts) {
                            Entry entry = new Entry().setAccount(account);
                            rows.add(entry);
                        }
                        entries.saveAll(rows).stream().map(View::new).toList();
                    }
                }
                """;
        assertThat(reads(code)).isEmpty();
        for (String change : List.of(code.replace("rows.add(entry);", "rows.add(entry); rows.add(load());"),
                code.replace("setAccount(account)", "setAccount(manager.getReference(Account.class, id))"),
                code.replace("rows.add(entry);", "entry.setId(1L); rows.add(entry);"),
                code.replace("rows.add(entry);", "change(rows); rows.add(entry);"))) {
            assertThat(reads(change)).as(change).containsExactly(15);
        }
    }

    @Test
    public void newRowsPassedToServiceRequireAllCallersToAgree() {
        String code = """
                @Entity class Entry { @Id @GeneratedValue Long id; @OneToMany List<Item> items; }
                interface Entries extends JpaRepository<Entry, Long> {}
                class View { public View(Entry row) { count = row.getItems().size(); } }
                class Store {
                    Entries entries;
                    public void saveAll(List<Entry> rows) {
                        entries.saveAll(rows).stream().map(View::new).toList();
                    }
                }
                class Importer {
                    Store store;
                    public void create(List<String> names) {
                        List<Entry> input = names.stream().map(name -> new Entry().setName(name)).toList();
                        store.saveAll(input);
                    }
                }
                """;
        assertThat(reads(code)).isEmpty();
        assertThat(reads(code.replace("store.saveAll(input);", "store.saveAll(input); store.saveAll(existing);")))
                .containsExactly(7);
        assertThat(reads(code.replace("new Entry().setName(name)", "find(name)"))).containsExactly(7);
    }

    @Test
    public void adjacentReadsShareOneLoadExceptAfterMutationOrIdAccess() {
        String code = """
                @Entity class Entry { @ManyToOne(fetch=FetchType.LAZY) Account account; }
                class Store {
                    public void read(List<Entry> rows) {
                        for (Entry entry : rows) {
                            String name = entry.getAccount().getName();
                            String login = entry.getAccount().getLogin();
                        }
                    }
                }
                """;
        assertThat(reads(code)).containsExactly(5);
        assertThat(reads(code.replace(".getName();", ".getName(); mutate(entry);"))).containsExactly(5, 6);
        assertThat(reads(code.replace(".getName();", ".getId();"))).containsExactly(6);
    }
}
