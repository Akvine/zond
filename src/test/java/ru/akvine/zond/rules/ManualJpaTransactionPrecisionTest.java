package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.concurrency.JpaLockWithoutTransactionRule;
import ru.akvine.zond.rules.logical.JpaWriteWithoutTransactionRule;
import ru.akvine.zond.rules.performance.MissingReadOnlyTransactionRule;

import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class ManualJpaTransactionPrecisionTest {
    private static final String DAO = """
            import jakarta.persistence.*;
            import org.hibernate.Session;
            import org.hibernate.Transaction;

            @Entity class Product { @Id public long id; public int price; }
            class Stock {
                public void run(%1$s session, %1$s other) {
                    %2$s
                    %3$s
                }
            }
            """;

    public record Case(String type, String setup, boolean active) {
    }

    public static Stream<Case> transactions() {
        Stream.Builder<Case> examples = Stream.builder();
        for (String type : new String[] {"EntityManager", "Session"}) {
            boolean hibernate = type.equals("Session");
            String begin = hibernate ? "session.beginTransaction();" : "session.getTransaction().begin();";
            String second = begin.replace("session", "other");
            String transaction = hibernate ? "Transaction" : "EntityTransaction";
            String named = hibernate ? "Transaction tx = session.beginTransaction();"
                    : "EntityTransaction tx = session.getTransaction(); tx.begin();";
            String access = transaction + " tx = session.getTransaction(); tx.begin();";
            String alias = type + " alias = session;";
            examples.add(new Case(type, begin, true));
            examples.add(new Case(type, named, true));
            examples.add(new Case(type, named + transaction + " copy = tx; copy.commit();", false));
            examples.add(new Case(type, named + "tx.commit();", false));
            examples.add(new Case(type, named + "tx.rollback();", false));
            examples.add(new Case(type, begin + "session.getTransaction().commit();", false));
            examples.add(new Case(type, access, true));
            examples.add(new Case(type, access + "tx.rollback();", false));
            examples.add(new Case(type, begin + transaction + " tx = session.getTransaction(); tx.commit();", false));
            examples.add(new Case(type, alias + begin.replace("session", "alias"), true));
            examples.add(new Case(type, alias + begin + "alias.getTransaction().commit();", false));
            examples.add(new Case(type, second, false));
            examples.add(new Case(type, begin + second + "other.getTransaction().commit();", true));
            examples.add(new Case(type, begin + second + "session.getTransaction().commit();", false));
            examples.add(new Case(type, begin + "session.getTransaction().rollback();" + second, false));
            examples.add(new Case(type, second + begin + "other.getTransaction().rollback();", true));
            examples.add(new Case(type, named + "tx.commit();" + begin, true));
            examples.add(new Case(type, named + "tx.rollback(); tx.begin();", true));
        }
        examples.add(new Case("Session", "session.beginTransaction().commit();", false));
        examples.add(new Case("Session", "session.beginTransaction().rollback();", false));
        examples.add(new Case("Session", "session.beginTransaction(); other.beginTransaction().commit();", true));
        return examples.build();
    }

    @ParameterizedTest
    @MethodSource("transactions")
    public void locksFlushAndBulkStatementsRequireTheTransactionOfTheirOwnSession(Case example) {
        String flush = DAO.formatted(example.type(), example.setup(), "session.flush();");
        String update = DAO.formatted(example.type(), example.setup(),
                "session.createQuery(\"update Product p set p.price = 20\").executeUpdate();");
        String lock = DAO.formatted(example.type(), example.setup(),
                "session.find(Product.class, 1L, LockModeType.PESSIMISTIC_WRITE);");
        int expected = example.active() ? 0 : 1;
        JpaWriteWithoutTransactionRule write = new JpaWriteWithoutTransactionRule();
        assertThat(RuleTests.lines(write, flush)).as("flush").hasSize(expected);
        assertThat(RuleTests.lines(write, update)).as("executeUpdate").hasSize(expected);
        assertThat(RuleTests.lines(new JpaLockWithoutTransactionRule(), lock)).as("lock").hasSize(expected);
    }

    @Test
    public void conditionsAndDeferredCommitsDoNotEndEveryExecution() {
        String prefix = "Transaction tx = session.beginTransaction();";
        String conditional = DAO.formatted("Session", prefix + "if (other.isOpen()) { tx.commit(); }", "session.flush();");
        JpaWriteWithoutTransactionRule write = new JpaWriteWithoutTransactionRule();
        assertThat(RuleTests.lines(write, conditional)).isEmpty();
        String deferred = DAO.formatted("Session", prefix + "Runnable later = () -> tx.commit();", "session.flush();");
        assertThat(RuleTests.lines(write, deferred)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"findProductById", "readFirstProductById", "getAvailableById"})
    public void descriptiveSubjectIsEvidenceOnlyWithASpringDataContract(String name) {
        String source = """
                import jakarta.persistence.*;
                import org.springframework.data.jpa.repository.JpaRepository;
                import org.springframework.transaction.annotation.Transactional;
                @Entity class Product { @Id public Long id; }
                interface Stocks extends JpaRepository<Product,Long> { public Product %1$s(Long id); }
                class Pricing {
                    private Stocks stocks;
                    @Transactional public Product fetch(Long id) { return stocks.%1$s(id); }
                }
                """.formatted(name);
        MissingReadOnlyTransactionRule advice = new MissingReadOnlyTransactionRule();
        assertThat(RuleTests.checkProject(advice, Map.of("Source.java", source))).hasSize(1);
        String other = source.replace(" extends JpaRepository<Product,Long>", "");
        assertThat(RuleTests.checkProject(advice, Map.of("Source.java", other))).isEmpty();
    }
}
