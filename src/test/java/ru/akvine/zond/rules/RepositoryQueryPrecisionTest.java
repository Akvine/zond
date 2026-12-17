package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ModifyingQueryMisuseRule;
import ru.akvine.zond.rules.logical.QueryParameterMismatchRule;
import ru.akvine.zond.rules.logical.UnknownFieldInQueryRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class RepositoryQueryPrecisionTest {
    private static final String MODEL = """
            package shop;
            @Entity(name = "Buyer")
            class Customer {
                @Id Long id;
                String name;
                @Transient String preview;
                List<Order> orders;
            }
            @Entity class Order { Long id; Customer buyer; String status; }
            """;

    public List<Violation> checkPaths(String code) {
        return RuleTests.checkProject(new UnknownFieldInQueryRule(), Map.of(
                "shop/Customer.java", MODEL, "shop/Repository.java", "package shop;\n" + code));
    }

    @Test
    public void namedEntitiesFullyQualifiedNamesExpressionsAndCountQuery() {
        List<Violation> problems = checkPaths("""
                interface Customers extends JpaRepository<Customer, Long> {
                    @Query(value = "from Buyer b where b.name = :name", countQuery = "select count(b) from Buyer b where b.nme = :name")
                    Page<Customer> named(String name, Pageable page);
                    @Query("select x.missing from shop.Customer as x")
                    List<String> qualified();
                    @Query("from #{#entityName} c where c.preview = :value")
                    List<Customer> expression(String value);
                    @NativeQuery("select c.wrong from Buyer c")
                    List<String> ignoreNative();
                }
                """);

        assertThat(problems).extracting(Violation::line).containsExactly(3, 5, 7);
        assertThat(problems.get(0).message()).contains("countQuery", "Customer.nme");
        assertThat(problems.get(1).message()).contains("Customer.missing");
        assertThat(problems.get(2).message()).contains("Customer.preview");
    }

    @Test
    public void nestedAndCorrelatedAliasesDoNotLeakBetweenScopes() {
        List<Violation> problems = checkPaths("""
                interface Customers {
                    @Query("from Buyer b where exists (select 1 from Order b where b.status = 'ok') and b.name = :name")
                    List<Customer> shadow(String name);
                    @Query("from Buyer b where exists (select 1 from Order o where o.buyer = b and b.wrong = o.status)")
                    List<Customer> correlated();
                    @Query("from Buyer x where exists (select 1 from Remote x where x.anything = 42)")
                    List<Customer> unknown();
                    @Query("select x.name from Buyer x union select x.status from Order x")
                    List<String> separate();
                }
                """);

        assertThat(problems).singleElement().satisfies(item -> assertThat(item.message()).contains("Customer.wrong"));
    }

    @Test
    public void joinsAndAliasCaseWithCommentsStringsAndSpel() {
        List<Violation> problems = checkPaths("""
                interface Customers {
                    @Query("select o.buyer . zip from Buyer B left join fetch b.orders as o where O.status = 'b.wrong' /* b.broken */")
                    List<String> address();
                    @Query("select a.name from Buyer a join Order o on o.buyer = a where o.bad = :value")
                    List<String> entityJoin(String value);
                    @Query("select c.name from Buyer c where c.name = :#{#c.filter} -- c.error")
                    List<String> comments(String value);
                }
                """);
        assertThat(problems).extracting(Violation::message).satisfiesExactly(
                message -> assertThat(message).contains("Customer.zip"),
                message -> assertThat(message).contains("Order.bad"));
    }

    @Test
    public void checksDaoFactoriesAndNamedQueriesButSkipsNativeAndUnrelatedCalls() {
        List<Violation> problems = checkPaths("""
                @NamedQueries({
                    @NamedQuery(name = "all", query = "from Buyer b where b.notMapped is null"),
                    @NamedQuery(name = "ok", query = "from Buyer b where b.name is not null")
                })
                class CustomerDao {
                    EntityManager em;
                    Session session;
                    public void query(SearchClient client, String suffix) {
                        String root = "from Buyer b ";
                        em.createQuery(root + "where b.lost is null", Customer.class);
                        session.createMutationQuery("update Buyer b set b.unknown = null");
                        em.createNativeQuery("select b.missing from Buyer b");
                        client.createQuery("select b.missing from Buyer b");
                        em.createQuery(root + suffix);
                    }
                }
                """);
        assertThat(problems).extracting(Violation::message).satisfiesExactly(
                message -> assertThat(message).contains("@NamedQuery", "Customer.notMapped"),
                message -> assertThat(message).contains("createQuery", "Customer.lost"),
                message -> assertThat(message).contains("createMutationQuery", "Customer.unknown"));
    }

    @Test
    public void respectsPropertyAccessAndUnknownParents() {
        List<Violation> problems = checkPaths("""
                @Entity class Account {
                    @Id public Long getId() { return 1L; }
                    public Customer getOwner() { return null; }
                }
                @Entity class Remote extends ExternalBase { }
                interface Accounts {
                    @Query("select a.owner.name from Account a")
                    List<String> names();
                    @Query("select c.bad from Account a join a.owner c")
                    List<String> missing();
                    @Query("select a.external from Remote a")
                    List<String> inherited();
                }
                """);
        assertThat(problems).singleElement().satisfies(item -> assertThat(item.message()).contains("Customer.bad"));
    }

    @Test
    public void discoversMisspelledCountAndNativeParametersWithoutReportingNamesInsideLiterals() {
        List<Violation> problems = RuleTests.check(new QueryParameterMismatchRule(), """
                interface Orders extends JpaRepository<Order, Long> {
                    @Query(value = "from Order o where o.id=:id", countQuery = "select count(*) from Order o where o.id=:idd")
                    Page<Order> pages(@Param(value = "id") Long key, Pageable page);
                    @NativeQuery("select '?8 :name' from orders where id=:missing or other_id=:missing /* :notBound */")
                    List<String> nativeExample();
                    @Query("select o from Order o where o.status = 'owner''s :name' and o.id=:id -- ?99")
                    List<Order> quoted(@Param(value = "id") Long key);
                    @NativeQuery("select created_at::date, $$ :name ?2 $$ from orders")
                    List<String> dialect();
                }
                """);
        assertThat(problems).extracting(Violation::message).satisfiesExactly(
                issue -> assertThat(issue).contains("countQuery", ":idd"),
                issue -> assertThat(issue).contains("nativeExample", ":missing"));
    }

    @Test
    public void checksNumberingRepeatedParametersAndDynamicProjections() {
        List<Violation> problems = RuleTests.check(new QueryParameterMismatchRule(), """
                interface Orders extends JpaRepository<Order, Long> {
                    @Query("from Order o where o.id = ?0")
                    Order zero(long id);
                    @Query("from Order o where o.id = ?2 or o.id = ?2")
                    <T> List<T> page(long id, Class<T> projection, Pageable page);
                    @Query("from Order o where o.id = ?1")
                    Order byIndex(@Param("id") long value);
                    @Query("from Order o where o.id in ?1")
                    List<Order> values(long... values);
                    @Query("from Order o where o.id = ?99999999999999")
                    Order huge(long id);
                }
                """);
        assertThat(problems).extracting(Violation::line).containsExactly(2, 4, 10);
    }

    @Test
    public void spelReferencesAndDuplicateNames() {
        List<Violation> problems = RuleTests.check(new QueryParameterMismatchRule(), """
                interface Orders {
                    @Query("from Order o where o.id=:#{#filter.enabled ? #filter.id : #fallback.id}")
                    List<Order> spel(@Param("filter") Filter one, @Param("fallback") Filter two);
                    @Query("from Order o where o.id=?#{[0].id}")
                    List<Order> byIndex(@Param("filter") Filter filter);
                    @Query("from Order o where o.id=:id")
                    List<Order> duplicate(@Param("id") long a, @Param(value="id") long b);
                    @Query("from Order o where o.id=:#{#identifier.value}")
                    List<Order> wrongPrefix(@Param("id") Long unused, @Param("identifier") Key key);
                }
                """);
        assertThat(problems).extracting(Violation::line).containsExactly(6, 8);
        assertThat(problems.getFirst().message()).contains("несколько параметров");
    }

    @Test
    public void distinguishesScalarInListFromCollectionAndBinaryBindings() {
        List<Violation> problems = RuleTests.check(new QueryParameterMismatchRule(), """
                interface Orders {
                    @Query("from Order o where o.id in (:first, :second)")
                    List<Order> legal(long first, long second);
                    @Query("from Order o where o.id in ?1")
                    List<Order> wrong(long only);
                    @Query("from Order o where o.id = ?1")
                    List<Order> wrongScalar(List<Long> ids);
                    @Query("from Order o where o.signature = :signature")
                    List<Order> bytes(byte[] signature);
                }
                """);
        assertThat(problems).extracting(Violation::line).containsExactly(4, 6);
    }

    @Test
    public void detectsOuterCommandWithCteAndIgnoresReturningInsideStrings() {
        List<Integer> lines = RuleTests.lines(new ModifyingQueryMisuseRule(), """
                interface Orders {
                    @NativeQuery("/* hint */ with selected as (select id from orders) update orders set note = 'returning id'")
                    int update();
                    @Modifying @Query("select count(o) from Order o")
                    int read();
                    @NativeQuery("with deleted as (delete from orders returning id) select id from deleted")
                    List<Long> deleteAndRead();
                    @NativeQuery("delete from orders returning id")
                    List<Long> returned();
                    @Modifying @Query("/* DELETE */ update Order o set o.state='ok'")
                    int accepted();
                }
                """);
        assertThat(lines).containsExactly(2, 4);
    }

    @Test
    public void verifiesAssignmentsWithoutAliasAndKeepsFunctionArgumentsSeparate() {
        List<Violation> problems = checkPaths("""
                interface Customers {
                    @Query("update Buyer set name = coalesce(:name, name), nmae = :other where id = :id")
                    int typo(String name, String other, long id);
                    @Query("update Order set buyer.preview = null")
                    int nested();
                    @Query("update Buyer b set b.name = :name where b.id=:id")
                    int valid(String name, long id);
                }
                """);
        assertThat(problems).extracting(Violation::message).satisfiesExactly(
                item -> assertThat(item).contains("Customer.nmae"),
                item -> assertThat(item).contains("Customer.preview"));
    }

    @Test
    public void checksParameterStylePerJpqlStatement() {
        List<Integer> lines = RuleTests.lines(new QueryParameterMismatchRule(), """
                interface Orders extends JpaRepository<Order, Long> {
                    @Query("from Order o where o.status=:state and o.id=?2")
                    Order mixed(String state, long id);
                    @Query("from Order o where o.status=:state and o.id=:#{#filter.id}")
                    Order spel(String state, Filter filter);
                    @Query(value="from Order o where o.id=?1", countQuery="select count(o) from Order o where o.id=:id")
                    Page<Order> separate(long id, Pageable page);
                }
                """);
        assertThat(lines).containsExactly(2);
    }

    @Test
    public void returningInsideCteOrParameterDoesNotHideMissingModifying() {
        List<Integer> lines = RuleTests.lines(new ModifyingQueryMisuseRule(), """
                interface Orders {
                    @NativeQuery("with old as (delete from archived returning id) update orders set status = 'old'")
                    int update();
                    @Query("update Order o set o.status=:returning")
                    int rename(String returning);
                    @NativeQuery("update orders set state=1 output inserted.id")
                    List<Long> returned();
                }
                """);
        assertThat(lines).containsExactly(2, 4);
    }

    @Test
    public void resolvesRepositoryConstantsAndPreservesDynamicUnknowns() {
        List<Violation> problems = RuleTests.check(new QueryParameterMismatchRule(), """
                interface Orders {
                    String PREFIX = "select o from Order o ";
                    String ID = "customerId";
                    @Query(PREFIX + "where o.id = :wrong")
                    List<Order> missing();
                    @Query(PREFIX + "where o.id = :customerId")
                    List<Order> ok(@Param(ID) Long key);
                    @Query(PREFIX + "where o.id = :external")
                    List<Order> unknown(@Param(External.NAME) Long id);
                }
                """);
        assertThat(problems).singleElement().satisfies(item -> assertThat(item.message()).contains(":wrong"));
    }
}
