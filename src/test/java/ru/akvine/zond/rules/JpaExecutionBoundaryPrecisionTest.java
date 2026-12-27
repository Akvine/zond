package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.concurrency.JpaLockWithoutTransactionRule;
import ru.akvine.zond.rules.exceptions.PessimisticLockWithoutHandlingRule;
import ru.akvine.zond.rules.logical.BulkUpdateWithoutVersionRule;
import ru.akvine.zond.rules.logical.JpaWriteWithoutTransactionRule;
import ru.akvine.zond.rules.logical.ModifyingWithoutTransactionalRule;
import ru.akvine.zond.rules.logical.WriteInReadOnlyTransactionRule;
import ru.akvine.zond.rules.performance.MissingReadOnlyTransactionRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class JpaExecutionBoundaryPrecisionTest {
    private static final String DAO = """
            import jakarta.persistence.*;
            import org.springframework.transaction.annotation.*;
            @Entity class Product { @Id public long id; }
            class Service {
                @PersistenceContext private EntityManager em;
                public void run() {
                    %s
                }
            }
            """;

    private static final String REPOSITORY = """
            import jakarta.persistence.*;
            import org.springframework.data.jpa.repository.*;
            import org.springframework.transaction.annotation.*;
            @Entity class Product { @Id public long id; }
            interface Stocks extends JpaRepository<Product,Long> {
                @Lock(LockModeType.PESSIMISTIC_WRITE)
                public Product findLockedById(Long id);
            }
            class Service {
                private Stocks stocks;
                public Product fetch(Long id) { return stocks.findLockedById(id); }
            }
            """;

    private static final String VERSIONED = """
            import jakarta.persistence.*;
            import org.springframework.data.jpa.repository.*;
            import org.springframework.data.jpa.repository.Query;
            @MappedSuperclass
            class Root {
                @Version @Column(name="stamp") public long revision;
            }
            @Entity(name="Entry") @Table(name="ledger")
            class Article extends Root {
                @Id public long id;
                public String name;
            }
            interface Articles extends JpaRepository<Article, Long> {
                @Modifying @Query("%s")
                public int change();
            }
            """;

    private final JpaLockWithoutTransactionRule locks = new JpaLockWithoutTransactionRule();
    private final JpaWriteWithoutTransactionRule writes = new JpaWriteWithoutTransactionRule();

    @ParameterizedTest
    @ValueSource(strings = {"READ", "WRITE", "OPTIMISTIC", "OPTIMISTIC_FORCE_INCREMENT",
            "PESSIMISTIC_WRITE", "PESSIMISTIC_READ", "PESSIMISTIC_FORCE_INCREMENT"})
    public void lockingRequiresATransactionAtExecution(String mode) {
        String body = "em.createQuery(\"from Product\").setLockMode(LockModeType." + mode + ").getResultList();";
        String code = DAO.formatted(body);
        assertThat(RuleTests.lines(locks, code)).hasSize(1);
        assertThat(RuleTests.lines(locks, code.replace("public void", "@Transactional public void"))).isEmpty();
        assertThat(RuleTests.lines(locks, code.replace(".getResultList()", ""))).isEmpty();
        assertThat(RuleTests.lines(locks, code.replace(".getResultList()", ".setLockMode(LockModeType.NONE).getResultList()"))).isEmpty();
        assertThat(RuleTests.lines(locks, code.replace("LockModeType." + mode, "LockModeType.NONE"))).isEmpty();
    }

    @Test
    public void handlesModeAliasesStoredQueriesAndNonPersistenceObjects() {
        String read = """
                TypedQuery<Product> rows = em.createQuery("from Product", Product.class);
                LockModeType mode = LockModeType.PESSIMISTIC_READ;
                rows.setLockMode(mode);
                rows.getSingleResult();
                """;
        String code = DAO.formatted(read);
        String reset = code.replace("rows.getSingleResult()", "rows.setLockMode(LockModeType.NONE); rows.getSingleResult()");
        assertThat(RuleTests.lines(locks, code)).hasSize(1);
        assertThat(RuleTests.lines(locks, reset)).isEmpty();
        assertThat(RuleTests.lines(locks, code.replace("jakarta.persistence", "custom.persistence"))).isEmpty();
        PessimisticLockWithoutHandlingRule handling = new PessimisticLockWithoutHandlingRule();
        assertThat(RuleTests.checkProject(handling, Map.of("Source.java", code))).hasSize(1);
        assertThat(RuleTests.checkProject(handling, Map.of("Source.java", reset))).isEmpty();
        assertThat(RuleTests.checkProject(handling, Map.of("Source.java",
                DAO.formatted("em.find(Product.class, \"PESSIMISTIC_WRITE\");")))).isEmpty();
    }

    @Test
    public void respectsCrudDefaultsPropagationCallersAndExplicitCommit() {
        assertThat(RuleTests.lines(locks, REPOSITORY)).hasSize(1);
        assertThat(RuleTests.lines(locks, REPOSITORY.replace("findLockedById", "findById")
                .replace("public Product", "public java.util.Optional<Product>"))).isEmpty();
        assertThat(RuleTests.lines(locks, REPOSITORY.replace("@Lock", "@Transactional @Lock"))).isEmpty();
        String service = REPOSITORY.replace("public Product fetch", "@Transactional public Product fetch");
        assertThat(RuleTests.lines(locks, service)).isEmpty();
        assertThat(RuleTests.lines(locks, service.replace("@Lock",
                "@Transactional(propagation=Propagation.NOT_SUPPORTED) @Lock"))).hasSize(1);
        assertThat(RuleTests.lines(locks, service.replace("@Transactional ",
                "@Transactional(propagation=Propagation.SUPPORTS) "))).hasSize(1);
        String find = "em.find(Product.class,1L,LockModeType.OPTIMISTIC);";
        String begin = "em.getTransaction().begin();";
        assertThat(RuleTests.lines(locks, DAO.formatted(begin + find))).isEmpty();
        assertThat(RuleTests.lines(locks, DAO.formatted(begin + "em.getTransaction().commit();" + find))).hasSize(1);
        String inner = DAO.formatted(find).replace("public void run()",
                "@Transactional public void start() { run(); } private void run()");
        assertThat(RuleTests.lines(locks, inner)).isEmpty();
        assertThat(RuleTests.lines(locks, inner.replace("private void run()", "public void another(){ run(); } private void run()"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"em.persist(row);", "em.remove(row);", "em.merge(row);", "em.flush();",
            "em.createQuery(\"delete from Product\").executeUpdate();",
            "Query stmt = em.createNativeQuery(\"update product set state=0\"); stmt.executeUpdate();"})
    public void entityAndBulkChangesRequireATransaction(String statement) {
        String source = DAO.formatted("Product row = new Product(); " + statement);
        assertThat(RuleTests.lines(writes, source)).hasSize(1);
        assertThat(RuleTests.lines(writes, source.replace("public void", "@Transactional public void"))).isEmpty();
        assertThat(RuleTests.lines(writes, source.replace("jakarta.persistence", "other"))).isEmpty();
    }

    @Test
    public void readAndExtendedContextAreNotSynchronousWrites() {
        assertThat(RuleTests.lines(writes, DAO.formatted("em.clear(); em.createQuery(\"from Product\").getResultList();"))).isEmpty();
        assertThat(RuleTests.lines(writes, DAO.formatted("em.persist(new Product());")
                .replace("@PersistenceContext", "@PersistenceContext(type=PersistenceContextType.EXTENDED)"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"update Entry e set e.name='new'", "update Entry e set e.name='revision'",
            "update Entry e set e.name='new' where e.revision=0",
            "update Entry e set e.name='new' /* e.revision=e.revision+1 */",
            "update Entry e set e.name='new', e.revision=e.revision",
            "update Entry e set e.name='new', e.revision=e.revision+0"})
    public void versionMustChangeInTheAssignmentList(String sql) {
        BulkUpdateWithoutVersionRule rule = new BulkUpdateWithoutVersionRule();
        String template = VERSIONED.formatted(sql);
        assertThat(RuleTests.lines(rule, template)).hasSize(1);
        assertThat(RuleTests.lines(rule, template.replace("update Entry", "update #{#entityName}"))).hasSize(1);
        assertThat(RuleTests.lines(rule, template.replace("update Entry", "update versioned Entry"))).isEmpty();
        assertThat(RuleTests.lines(rule, template.replace("update Entry", "update Other"))).isEmpty();
        String nativeQuery = template.replace("@Query(\"", "@Query(nativeQuery=true, value=\"")
                .replace("update Entry", "update ledger").replace("e.revision", "e.stamp");
        assertThat(RuleTests.lines(rule, nativeQuery)).hasSize(1);
    }

    @Test
    public void repositoryAnnotationsStillApplyWithoutGeneratedImplementationSources() {
        String read = REPOSITORY.replace("public Product fetch", "@Transactional public Product fetch")
                .replace("findLockedById", "findProductById");
        MissingReadOnlyTransactionRule advice = new MissingReadOnlyTransactionRule();
        assertThat(RuleTests.checkProject(advice, Map.of("Dao.java", read))).isEmpty();
        assertThat(RuleTests.checkProject(advice, Map.of("Dao.java", read.replace("PESSIMISTIC_WRITE", "NONE")))).hasSize(1);
        String write = read.replace("@Lock(LockModeType.PESSIMISTIC_WRITE)",
                "@Modifying @Query(\"delete from Product p where p.id = ?1\")")
                .replace("Product findProductById", "int expire").replace("stocks.findProductById", "stocks.expire")
                .replace("@Transactional public Product", "@Transactional(readOnly=true) public int");
        WriteInReadOnlyTransactionRule rule = new WriteInReadOnlyTransactionRule();
        assertThat(RuleTests.checkProject(rule, Map.of("Dao.java", write))).hasSize(1);
        assertThat(RuleTests.checkProject(rule, Map.of("Dao.java", write.replace("@Modifying",
                "@Transactional(propagation=Propagation.REQUIRES_NEW) @Modifying")))).isEmpty();
        ModifyingWithoutTransactionalRule boundary = new ModifyingWithoutTransactionalRule();
        assertThat(RuleTests.checkProject(boundary, Map.of("Dao.java", write))).isEmpty();
        assertThat(RuleTests.checkProject(boundary, Map.of("Dao.java", write.replace("@Modifying",
                "@Transactional(propagation=Propagation.NOT_SUPPORTED) @Modifying")))).hasSize(1);
    }

    @Test
    public void aProxiedAndAnInternalInvocationHaveSeparateTransactionBoundaries() {
        String source = """
                import jakarta.persistence.*;
                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;
                @Entity class Product { @Id public long id; }
                @Service class Inventory {
                    @PersistenceContext private EntityManager em;
                    @Transactional public void run() { save(); }
                    @Transactional public void save() {
                        Product row = em.find(Product.class, 1L, LockModeType.PESSIMISTIC_WRITE);
                        em.merge(row);
                    }
                }
                @Service class OrderService {
                    private Inventory inventory;
                    public void place() { inventory.save(); }
                }
                """;
        assertThat(RuleTests.lines(locks, source)).isEmpty();
        assertThat(RuleTests.lines(writes, source)).isEmpty();
        String withoutOuter = source.replace("@Transactional public void run", "public void run");
        assertThat(RuleTests.lines(locks, withoutOuter)).hasSize(1);
        assertThat(RuleTests.lines(writes, withoutOuter)).hasSize(1);
    }
}
