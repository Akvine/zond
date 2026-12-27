package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.EntityManagerClearBeforeFlushRule;
import ru.akvine.zond.rules.logical.EntityRefreshLosesChangesRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class PersistenceChangesPrecisionTest {
    private static final String LOAD = "Order order = em.find(Order.class, 1L); ";

    @ParameterizedTest
    @ValueSource(strings = {
            "em.flush(); order.setId(id);",
            "order.setId(id); if (save) { em.flush(); }",
            "Order alias = order; alias.setId(id);",
            "order.setId(id); Runnable later = () -> em.flush();",
            "order.setId(id); other.flush();",
            "order.setId(id); em.flush(); order.setName(name);",
            "order.setName(name); em.refresh(another);"
    })
    public void changesAfterSynchronizationOrWithNoGuaranteedFlush(String changes) {
        assertThat(new EntityRefreshLosesChangesRule().checkContext(sample(
                source(LOAD + changes + " em.refresh(order);")))).hasSize(1);
        assertThat(new EntityManagerClearBeforeFlushRule().checkContext(sample(
                source(LOAD + changes + " em.clear();")))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "order.setId(id); em.flush();",
            "if (save) { order.setId(id); em.flush(); }",
            "Order alias = order; alias.setId(id); em.flush();",
            "Runnable later = () -> order.setId(id);",
            "em.detach(order); order.setId(id);",
            "order = new Order(); order.setId(id);",
            "em.clear(); order.setName(name);"
    })
    public void flushedUnmanagedAndDeferredDataAreNotReported(String changes) {
        assertThat(new EntityManagerClearBeforeFlushRule().checkContext(sample(
                source(LOAD + changes + " em.clear();")))).isEmpty();
    }

    @Test
    public void earlierRefreshConsumesChangesOnce() {
        String flow = source(LOAD + " order.setId(id); em.refresh(order); em.refresh(order); em.clear();");
        assertThat(new EntityRefreshLosesChangesRule().checkContext(sample(flow))).hasSize(1);
        assertThat(new EntityManagerClearBeforeFlushRule().checkContext(sample(flow))).isEmpty();
    }

    @Test
    public void manageThroughPersistAndReadViaSecondReference() {
        String flow = source("Order order = new Order(); em.persist(order); em.flush(); "
                + "Order alias = order; order.setName(name); em.refresh(alias);");
        assertThat(new EntityRefreshLosesChangesRule().checkContext(sample(flow))).hasSize(1);
    }

    private String source(String body) {
        return "class Orders { public void run(EntityManager em, EntityManager other, boolean save) { "
                + body + " } }";
    }

    @Test
    public void periodicFlushMustFollowTheMutation() {
        String body = "for (Order order : orders) { em.persist(order); if (++count % 50 == 0) { em.clear(); } }";
        EnterpriseSamples.verify(new EntityManagerClearBeforeFlushRule(), source(body),
                source(body.replace("em.clear();", "em.flush(); em.clear();")));
    }

    @Test
    public void loopAndIfRetainTheContextFirstUsedInTheBody() {
        for (String body : java.util.List.of("if (save) { em.persist(another); }",
                "for (Order order : orders) { em.persist(order); }")) {
            EnterpriseSamples.verify(new EntityManagerClearBeforeFlushRule(), source(body + " em.clear();"),
                    source(body + " em.flush(); em.clear();"));
        }
    }

    @Test
    public void helperAndAliasesShareEntityIdentity() {
        String code = """
                class Shop {
                    public void update(Order item) { item.price = 5; }
                    public void run(EntityManager em) {
                        EntityManager context = em;
                        Order row = context.getReference(Order.class, 1L);
                        update(row);
                        em.refresh(row);
                    }
                }
                """;
        EnterpriseSamples.verify(new EntityRefreshLosesChangesRule(), code,
                code.replace("em.refresh", "context.flush(); em.refresh"));
    }

    @Test
    public void explicitNonPersistentFieldsAndUnreachableUpdatesAreSkipped() {
        String flow = "@Entity class Order { @Transient String label; @Column(updatable=false) String createdBy; } "
                + source(LOAD + " order.setLabel(name); order.setCreatedBy(name); if (false) { order.setName(name); } em.clear();");
        assertThat(new EntityManagerClearBeforeFlushRule().checkContext(sample(flow))).isEmpty();
    }
}
