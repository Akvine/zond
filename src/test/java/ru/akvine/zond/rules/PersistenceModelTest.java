package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.*;

import static org.assertj.core.api.Assertions.assertThat;

class PersistenceModelTest {
    @Test
    void mergeReturnsADifferentManagedInstance() {
        assertThat(RuleTests.lines(new InvalidEntityStateRule(), """
                class A {
                    EntityManager em;
                    void use() {
                        Order order=em.find(Order.class,1); Order alias=order;
                        em.detach(alias);
                        Order managed=em.merge(order);
                        em.refresh(managed);
                        em.remove(order);
                        em.remove(managed);
                        em.merge(managed);
                    }
                    void other(boolean flag) {
                        Order o=new Order();
                        em.persist(o);
                        if (flag) em.clear();
                        em.refresh(o);
                    }
                    void detached() {
                        Order o=em.find(Order.class,1);
                        em.clear();
                        em.persist(o);
                    }
                }
                """)).containsExactly(8,10,21);
    }

    @Test
    void sessionAliasesAndInitializedCollections() {
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(), """
                class Order { @OneToMany List<Item> items; }
                class A {
                    SessionFactory factory;
                    void bad(Session session) {
                        var alias=session;
                        Order o=session.find(Order.class,1);
                        alias.close();
                        session.flush();
                        o.getItems().size();
                    }
                    void ok(Session session) {
                        Order o=session.find(Order.class,1);
                        Hibernate.initialize(o.getItems());
                        session.close();
                        o.getItems().size();
                    }
                    void resource() {
                        Session s=factory.openSession();
                        try (s) { s.flush(); }
                        s.flush();
                    }
                    void proxy(Session s) {
                        Order o=s.getReference(Order.class,1);
                        s.clear();
                        o.getId();
                        o.getNumber();
                    }
                }
                """)).containsExactly(8,9,20,26);
    }

    @Test
    void earlyReturnAndQualifiedField() {
        String code = """
                class A {
                    EntityManager em;
                    void one(boolean keep) {
                        var order=em.find(Order.class,1);
                        if(keep) return;
                        else this.em.detach(order);
                        em.remove(order);
                    }
                    void two(boolean close) {
                        if(close) { em.close(); return; }
                        em.flush();
                    }
                    void three(boolean close) {
                        if(close) em.close();
                        else return;
                        this.em.flush();
                    }
                }
                """;
        assertThat(RuleTests.lines(new InvalidEntityStateRule(),code)).containsExactly(7);
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(),code)).containsExactly(16);
    }
}
