package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.ClosedHibernateSessionRule;
import ru.akvine.zond.rules.logical.InvalidEntityStateRule;

import static org.assertj.core.api.Assertions.assertThat;

public class PersistenceContextPrecisionTest {
    @Test
    public void repeatedLoadPreservesIdentityUntilClearOrDetach() {
        String code = """
                class Store {
                    void read(EntityManager em) {
                        Order one = em.find(Order.class, 1L);
                        Order other = em.getReference(Order.class, 1L);
                        Order independent = em.find(Order.class, 2L);
                        em.detach(one);
                        em.refresh(other);
                        em.refresh(independent);
                        Order reloaded = em.find(Order.class, 1L);
                        em.refresh(reloaded);
                        em.clear();
                        Order again = em.find(Order.class, 1L);
                        em.remove(again);
                        em.refresh(reloaded);
                    }
                }
                """;
        assertThat(RuleTests.lines(new InvalidEntityStateRule(), code)).containsExactly(7, 14);
    }

    @Test
    public void containsEliminatesImpossibleBranchesForEachLifecycleState() {
        String code = """
                class Store {
                    void apply(EntityManager em) {
                        Order order = new Order();
                        if (em.contains(order)) { em.refresh(order); }
                        em.persist(order);
                        if (!em.contains(order)) { em.detach(order); }
                        em.refresh(order);
                        em.remove(order);
                        if (em.contains(order)) { em.merge(order); }
                        em.persist(order);
                        em.refresh(order);
                        em.detach(order);
                        if (em.contains(order)) { em.remove(order); }
                        if (!em.contains(order)) { em.refresh(order); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new InvalidEntityStateRule(), code)).containsExactly(14);
    }

    @Test
    public void mergingIntoAnotherContextDoesNotReattachTheOriginal() {
        String code = """
                class Store {
                    void update(EntityManagerFactory factory) {
                        EntityManager one = factory.createEntityManager();
                        EntityManager two = factory.createEntityManager();
                        Order original = one.find(Order.class, 1);
                        two.refresh(original);
                        one.detach(original);
                        Order copy = two.merge(original);
                        two.refresh(copy);
                        two.remove(original);
                    }
                }
                """;
        assertThat(RuleTests.lines(new InvalidEntityStateRule(), code)).containsExactly(6, 10);
    }

    @Test
    public void loadingTheSameEntityInitializesAnExistingProxyOnlyForItsOwnId() {
        String code = """
                class Store {
                    void load(Session session) {
                        Order first = session.getReference(Order.class, 1);
                        Order second = session.getReference(Order.class, 2);
                        session.find(Order.class, 1);
                        session.close();
                        first.getName();
                        second.getName();
                    }
                }
                """;
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(), code)).containsExactly(8);
    }
}
