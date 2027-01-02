package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.ClosedHibernateSessionRule;
import ru.akvine.zond.rules.logical.InvalidEntityStateRule;

import static org.assertj.core.api.Assertions.assertThat;

public class PersistenceIdentityTest {
    private static final String RELATIONS = """
            import jakarta.persistence.*;
            import org.hibernate.Hibernate;
            @MappedSuperclass class Item {
                @OneToMany public List<Line> getLines(){ return null; }
                @Id public long getCode(){ return 0L; }
            }
            @Entity class Order extends Item {
                @ManyToMany(fetch=FetchType.EAGER) List<Line> paid;
                @org.hibernate.annotations.Fetch(org.hibernate.annotations.FetchMode.JOIN)
                @OneToMany List<Line> gifts;
                @Transient List<Line> temp;
            }
            class Store {
                void fetch(EntityManager em, boolean flag, PersistenceUnitUtil util) {
                    Order order = em.find(Order.class, 1L);
                    %s
                    em.detach(order);
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"session.find(Order.class, copy);", "load(session, copy);", "load(session, id);"})
    public void identifiesAKeyInTheContextOfTheCall(String warm) {
        String code = """
                class Store {
                    private void load(Session s, long key){ s.find(Order.class, key); }
                    void run(Session session, long id, long other){
                        Order first = session.getReference(Order.class, id);
                        Order second = session.getReference(Order.class, other);
                        long copy = id;
                        %s
                        session.close();
                        first.getName();
                        second.getName();
                    }
                }
                """.formatted(warm);
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(), code)).containsExactly(10);
    }

    @Test
    public void twoCallsToOneFactoryHaveDifferentBindings() {
        String code = """
                class Store {
                    private Order load(EntityManager em, long k){ return em.find(Order.class, k); }
                    void run(EntityManager em, long id, long other) {
                        Order one = load(em, id);
                        Order two = load(em, other);
                        long copy = id;
                        Order alias = em.find(Order.class, copy);
                        em.detach(one);
                        em.refresh(two);
                        em.refresh(alias);
                    }
                }
                """;
        assertThat(RuleTests.lines(new InvalidEntityStateRule(), code)).containsExactly(10);
    }

    @Test
    public void anInjectedManagerIsSharedOnlyWithinTheSameTransaction(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) {
        String code = """
                import jakarta.persistence.*;
                import org.springframework.transaction.annotation.*;
                @Service class ServiceA {
                    @PersistenceContext EntityManager em;
                    @Transactional
                    public void run(ServiceB other, long key) {
                        Order one = em.find(Order.class, key);
                        Order two = other.read(em, key);
                        em.detach(one);
                        em.refresh(two);
                    }
                }
                @Service class ServiceB {
                    @Transactional%s
                    public Order read(EntityManager em, long k) { return em.find(Order.class, k); }
                }
                """;
        String config = "src/main/resources/application.properties";
        assertThat(new ProjectFixture(root).source("Example.java", code.formatted(""))
                .write(config, "spring.jpa.open-in-view=false").check(new InvalidEntityStateRule())).hasSize(1);
        String isolated = code.replace("Order two = other.read(em, key);", "other.read(em, key); Order two = one;")
                .replace("em.detach(one);", "").replace("return em.find(Order.class, k);", "em.clear(); return null;");
        assertThat(new ProjectFixture(root).source("Example.java", isolated.formatted("(propagation=Propagation.REQUIRES_NEW)"))
                .write(config, "spring.jpa.open-in-view=false").check(new InvalidEntityStateRule())).isEmpty();
    }

    @Test
    public void assigningNewKeyDoesNotInitializeOldProxy() {
        String code = """
                class Store {
                    void run(Session session, long id){
                        Order first = session.getReference(Order.class, id);
                        id++;
                        session.find(Order.class, id);
                        session.close();
                        first.getName();
                    }
                }
                """;
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(), code)).containsExactly(7);
    }

    @ParameterizedTest
    @ValueSource(strings = {"order.getLines().size();", "for(int i=0;i<3;i++){ order.getLines().size(); }"})
    public void cannotAssumeLoadOnASingleAlternative(String read) {
        String code = RELATIONS.formatted("if(flag){ order.getLines().size(); }", read);
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(), code)).containsExactly(18);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if(!Hibernate.isInitialized(order.getLines())){ return; } order.getLines().size();",
            "if(util.isLoaded(order, \"lines\")){ order.getLines().size(); }",
            "List<Line> alias=order.getLines(); if(Hibernate.isInitialized(alias)){alias.size();}",
            "order.getPaid().size(); order.getTemp().size(); order.getGifts().size();"
    })
    public void recognizesLoadedRelationsAndOnlyHonorsTheGuardedBranch(String read) {
        String code = RELATIONS.formatted("", read);
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(), code)).isEmpty();
    }

    @Test
    public void recognizesGuaranteedLoadAndInheritedIdentifier() {
        String code = RELATIONS.formatted("if(flag){order.getLines().size();}else{order.getLines().isEmpty();}",
                "order.getLines().size();");
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(), code)).isEmpty();
        code = RELATIONS.formatted("", "order.getCode(); order.getName();").replace("em.find(", "em.getReference(");
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(), code)).containsExactly(18);
        code = RELATIONS.formatted("", "order.getCode();").replace("em.find(", "em.getReference(");
        assertThat(RuleTests.lines(new ClosedHibernateSessionRule(), code)).isEmpty();
    }
}
