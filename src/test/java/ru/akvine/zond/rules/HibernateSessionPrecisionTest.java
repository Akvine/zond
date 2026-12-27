package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.BulkDeleteBypassesSoftDeleteRule;
import ru.akvine.zond.rules.logical.FilterBypassedOnKeyLoadRule;
import ru.akvine.zond.rules.logical.HibernateFilterParametersRule;
import ru.akvine.zond.rules.logical.ImmutableEntityWriteRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class HibernateSessionPrecisionTest {
    private static final String FILTER = """
            import jakarta.persistence.*;
            import org.hibernate.Session;
            import org.hibernate.annotations.*;
            @Entity
            @FilterDef(name="visible", parameters=@ParamDef(name="flag",type=Boolean.class))
            @Filter(name="visible", condition="archived = :flag")
            class OrderItem {
                @Id public long id;
                public boolean archived;

                public static OrderItem read(Session session, Session other) {
                    %s
                    return session.find(OrderItem.class, 2L);
                }
            }
            """;

    private static final String ENABLE = "session.enableFilter(\"visible\").setParameter(\"flag\", false);";
    private static final String LIST = "session.createSelectionQuery(\"from OrderItem\", OrderItem.class).uniqueResult()";
    private static final String KEY = "session.find(OrderItem.class, 2L)";
    private static final String SOFT = """
            import jakarta.persistence.*;
            import org.hibernate.annotations.*;
            import org.springframework.data.jpa.repository.*;
            @Entity
            @SQLDelete(sql="update category set archived=true where id=?")
            @SQLRestriction("archived=false")
            class Category {
                @Id public Long id;
                public boolean archived;
            }
            interface Catalog extends JpaRepository<Category, Long> {}
            """;

    @Test
    public void filterActivationBelongsToTheCurrentSessionAndTheSelectedEntity() {
        FilterBypassedOnKeyLoadRule rule = new FilterBypassedOnKeyLoadRule();
        String source = FILTER.formatted(ENABLE);
        assertThat(RuleTests.lines(rule, source)).containsExactly(13);
        assertThat(RuleTests.lines(rule, FILTER.formatted(""))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("session.enableFilter", "other.enableFilter"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace(KEY, LIST))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("parameters=", "applyToLoadByKey=true, parameters="))).isEmpty();
        assertThat(RuleTests.lines(rule, FILTER.formatted(ENABLE + " session.disableFilter(\"visible\");"))).isEmpty();
        assertThat(RuleTests.lines(rule, FILTER.formatted("if (needed) { " + ENABLE + " }"))).isEmpty();
        assertThat(RuleTests.lines(rule, FILTER.formatted("").replace("parameters=", "autoEnabled=true, parameters="))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("org.hibernate.Session", "custom.Session"))).isEmpty();
        assertThat(RuleTests.lines(rule, FILTER.formatted("Session alias=session;" + ENABLE.replace("session.", "alias.")))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"session.enableFilter(\"visible\");",
            "session.enableFilter(\"visible\").setParameter(\"missing\", true);",
            "session.enableFilter(\"visible\").setParameter(\"flag\", \"no\");",
            "org.hibernate.Filter f = session.enableFilter(\"visible\"); f.setParameter(\"missing\",true);"})
    public void parameterContractsIncludeIndividualFilterObjects(String setup) {
        String source = FILTER.formatted(setup).replace(KEY, LIST);
        assertThat(RuleTests.lines(new HibernateFilterParametersRule(), source)).hasSize(1);
    }

    @Test
    public void avoidsGuessingLateBindingsAndDisabledFilters() {
        HibernateFilterParametersRule rule = new HibernateFilterParametersRule();
        String input = FILTER.replace(KEY, LIST);
        assertThat(RuleTests.lines(rule, input.formatted(ENABLE))).isEmpty();
        assertThat(RuleTests.lines(rule, input.formatted("register(session.enableFilter(\"visible\"));"))).isEmpty();
        assertThat(RuleTests.lines(rule, input.formatted("org.hibernate.Filter f=session.enableFilter(\"visible\");"
                + "f.setParameter(\"flag\", true);"))).isEmpty();
        assertThat(RuleTests.lines(rule, input.formatted("session.enableFilter(\"visible\"); session.disableFilter(\"visible\");"))).isEmpty();
        assertThat(RuleTests.lines(rule, input.formatted(ENABLE).replace(":flag", ":unknown"))).hasSize(1);
        assertThat(RuleTests.lines(rule, input.formatted(ENABLE).replace("archived = :flag", "archived::int = 1 /* :unknown */"))).isEmpty();
    }

    @Test
    public void scopesDuplicateDefinitionsToTheirOwnEntitiesAndSkipsAmbiguousClients() {
        String first = FILTER.formatted(ENABLE);
        String second = first.replace("OrderItem", "Archive").replace("parameters=", "applyToLoadByKey=true, parameters=");
        String third = """
                import org.hibernate.Session;
                class Shared {
                    public void configure(Session session) { session.enableFilter("visible").setParameter("unknown", 1); }
                }
                """;
        ScanContext context = new ScanContext(Path.of("."), RuleTests.project(
                Map.of("OrderItem.java", first, "Archive.java", second, "Shared.java", third)), List.of(), List.of());
        assertThat(new FilterBypassedOnKeyLoadRule().checkContext(context)).singleElement()
                .extracting(Violation::message).asString().contains("OrderItem");
        assertThat(new HibernateFilterParametersRule().checkContext(context)).isEmpty();
    }

    @Test
    public void differentiatesSpringDataBulkOperationsFromOrdinaryRemoveAndNativeSql() {
        String service = """
                class Service {
                    public void remove(Catalog items, EntityManager em) {
                        items.deleteAllInBatch();
                        items.deleteAllByIdInBatch(java.util.List.of(1L));
                        items.deleteAll();
                        items.deleteById(1L);
                        em.createQuery("delete from Category c where c.id = 1").executeUpdate();
                        em.createNativeQuery("delete from category where id = 1").executeUpdate();
                        em.createNativeQuery("delete from another where id = 1").executeUpdate();
                    }
                }
                """;
        BulkDeleteBypassesSoftDeleteRule rule = new BulkDeleteBypassesSoftDeleteRule();
        assertThat(RuleTests.lines(rule, SOFT + service)).hasSize(4);
        String builtin = SOFT.replaceAll("(?m)^@SQLDelete.*$", "@SoftDelete");
        assertThat(RuleTests.lines(rule, builtin + service)).hasSize(1);
        assertThat(RuleTests.lines(rule, SOFT.replace("archived=true", "title='a'") + service)).isEmpty();
        String custom = SOFT.replace("Long> {}", """
                Long> {
                    @Modifying @Query("delete from #{#entityName} c where c.id = :id")
                    public int discard(long id);
                }
                """);
        assertThat(RuleTests.lines(rule, custom)).hasSize(1);
    }

    @Test
    public void writeRequiresAStableInstanceAndAnIntentToSynchronize() {
        String model = """
                import jakarta.persistence.*;
                import org.hibernate.annotations.Immutable;
                @Entity
                class Product {
                    @Id public long id;
                    @Immutable public String title;
                    public void setTitle(String value) { this.title = value; }
                }
                class Service {
                    public void rename(EntityManager em) {
                        Product target = em.find(Product.class, 1L);
                        Product alias = target;
                        alias.setTitle("new");
                        em.flush();
                    }
                }
                """;
        ImmutableEntityWriteRule rule = new ImmutableEntityWriteRule();
        assertThat(RuleTests.lines(rule, model)).containsExactly(13);
        assertThat(RuleTests.lines(rule, model.replace("em.flush();", ""))).isEmpty();
        assertThat(RuleTests.lines(rule, model.replace("alias.setTitle", "em.detach(target); alias.setTitle"))).isEmpty();
        assertThat(RuleTests.lines(rule, model.replace("alias = target", "alias = new Product()"))).isEmpty();
        assertThat(RuleTests.lines(rule, model.replace("@Immutable", "@Transient @Immutable"))).isEmpty();
        assertThat(RuleTests.lines(rule, model.replace("org.hibernate.annotations", "custom"))).isEmpty();
    }
}
