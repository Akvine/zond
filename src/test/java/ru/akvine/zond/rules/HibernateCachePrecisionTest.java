package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.logical.EntityChangeWithoutSaveRule;
import ru.akvine.zond.rules.logical.HibernateReadOnlyCacheWriteRule;
import ru.akvine.zond.rules.logical.JpaWriteWithoutTransactionRule;
import ru.akvine.zond.rules.performance.DisabledHibernateCacheRule;
import ru.akvine.zond.rules.performance.OpenInViewRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class HibernateCachePrecisionTest {
    private static final String SECOND_LEVEL = "hibernate.cache.use_second_level_cache";
    private static final String QUERY = "hibernate.cache.use_query_cache";
    private static final String SPRING = "spring.jpa.properties.";
    private static final String PRODUCT = """
            import jakarta.persistence.*;
            import org.hibernate.Session;
            import org.hibernate.annotations.Cache;
            import org.hibernate.annotations.CacheConcurrencyStrategy;
            @Entity
            @Cache(usage = CacheConcurrencyStrategy.READ_ONLY)
            class Product {
                @Id public long id;
                public int price;
                public void setPrice(int price) { this.price = price; }
                public void adjust(Session session) {
                    Product row = session.find(Product.class, 1L);
                    Product alias = row;
                    alias.setPrice(42);
                    session.flush();
                }
            }
            """;
    private static final String QUERY_SOURCE = """
            import org.hibernate.Session;
            import org.hibernate.query.Query;
            import org.hibernate.jpa.HibernateHints;
            class Titles {
                public void list(Session session) {
                    Query<String> titles = session.createQuery("select title from Book", String.class);
                    Query<String> alias = titles;
                    %s
                    titles.getResultList();
                }
            }
            """;

    private final HibernateReadOnlyCacheWriteRule updates = new HibernateReadOnlyCacheWriteRule();
    private final DisabledHibernateCacheRule disabled = new DisabledHibernateCacheRule();

    @Test
    public void changingACachedEntityIsDifferentFromChangingAnImmutableField() {
        assertThat(RuleTests.lines(updates, PRODUCT)).hasSize(1);
        assertThat(RuleTests.lines(updates, PRODUCT.replace("READ_ONLY", "READ_WRITE"))).isEmpty();
        assertThat(RuleTests.lines(updates, PRODUCT.replace("@Entity", "@Entity @org.hibernate.annotations.Immutable"))).isEmpty();
        assertThat(RuleTests.lines(updates, PRODUCT.replace("public int price", "@Column(updatable=false) public int price"))).isEmpty();
        assertThat(RuleTests.lines(updates, PRODUCT.replace("public int price", "@Transient public int price"))).isEmpty();
        assertThat(RuleTests.lines(updates, PRODUCT.replace("alias.setPrice(42)", "new Product().setPrice(42)"))).isEmpty();
    }

    @Test
    public void onlyDetachOfTheModifiedObjectBeforeSynchronizationPreventsTheUpdate() {
        String before = PRODUCT.replace("alias.setPrice(42);", "alias.setPrice(42); session.detach(row);");
        assertThat(RuleTests.lines(updates, before)).isEmpty();
        assertThat(RuleTests.lines(updates, before.replace("detach(row)", "evict(alias)"))).isEmpty();
        String other = before.replace("session.detach(row);", "Product other = session.find(Product.class, 2L); session.detach(other);");
        assertThat(RuleTests.lines(updates, other)).hasSize(1);
        assertThat(RuleTests.lines(updates, PRODUCT.replace("session.flush();", "session.flush(); session.clear();"))).hasSize(1);
        assertThat(RuleTests.lines(updates, PRODUCT.replace("alias.setPrice", "session.flush(); alias.setPrice"))).hasSize(1);
        assertThat(RuleTests.lines(updates, PRODUCT.replace("alias.setPrice(42);", "if (row.price == 0) { alias.setPrice(42); } else")
                .replace("session.flush();", "{ session.flush(); }"))).isEmpty();
    }

    @Test
    public void explicitDisablementTakesPrecedenceWithoutDoubleCounting() {
        ScanContext off = context(PRODUCT, new ConfigProperty(SPRING + SECOND_LEVEL, "false", 1));
        assertThat(disabled.checkContext(off)).hasSize(1);
        assertThat(updates.checkContext(off)).isEmpty();
        assertThat(disabled.checkContext(context(PRODUCT, new ConfigProperty(QUERY, "false", 1)))).isEmpty();
        assertThat(disabled.checkContext(context(PRODUCT, new ConfigProperty(SPRING + SECOND_LEVEL, "false", 1),
                new ConfigProperty(SECOND_LEVEL, "true", 2)))).isEmpty();
        assertThat(disabled.checkContext(context(PRODUCT, new ConfigProperty(SECOND_LEVEL, "${L2_ENABLED}", 1)))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"@jakarta.persistence.Cacheable", "@Cacheable", "@Cacheable(true)"})
    public void onlyEnabledJpaCacheIsAffected(String annotation) {
        ConfigProperty property = new ConfigProperty(SECOND_LEVEL, "false", 1);
        String model = PRODUCT.replace("@Cache(usage = CacheConcurrencyStrategy.READ_ONLY)", annotation);
        assertThat(disabled.checkContext(context(model, property))).hasSize(1);
        assertThat(disabled.checkContext(context(model.replace(annotation, "@Cacheable(false)"), property))).isEmpty();
        String spring = model.replace(annotation, "@org.springframework.cache.annotation.Cacheable(\"inventory\")");
        assertThat(disabled.checkContext(context(spring, property))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"alias.setCacheable(true);", "alias.setHint(HibernateHints.HINT_CACHEABLE, true);",
            "alias.setHint(\"org.hibernate.cacheable\", \"true\");"})
    public void queryUsesItsLastCacheSettingOnTheExecutedAlias(String setup) {
        ConfigProperty property = new ConfigProperty(SPRING + QUERY, "false", 1);
        String source = QUERY_SOURCE.formatted(setup);
        assertThat(disabled.checkContext(context(source, property))).hasSize(1);
        assertThat(disabled.checkContext(context(source.replace("titles.getResultList();", ""), property))).isEmpty();
        assertThat(disabled.checkContext(context(QUERY_SOURCE.formatted(setup + " titles.setCacheable(false);"), property))).isEmpty();
        assertThat(disabled.checkContext(context(QUERY_SOURCE.formatted(setup + " titles.setHint(\"org.hibernate.cacheable\", false);"), property))).isEmpty();
        assertThat(disabled.checkContext(context(source.replace("org.hibernate.Session", "example.Session"), property))).isEmpty();
        assertThat(disabled.checkContext(context(source, new ConfigProperty(SPRING + SECOND_LEVEL, "false", 1)))).isEmpty();
    }

    @Test
    public void repositoryHintsAreRecognizedIndependentlyOfSessionCalls() {
        ConfigProperty property = new ConfigProperty(SPRING + QUERY, "false", 1);
        String code = """
                import jakarta.persistence.QueryHint;
                import org.springframework.data.jpa.repository.QueryHints;
                interface Books {
                    @QueryHints(@QueryHint(name = "org.hibernate.cacheable", value = "true"))
                    public Book findByTitle(String title);
                }
                """;
        assertThat(disabled.checkContext(context(code, property))).hasSize(1);
        assertThat(disabled.checkContext(context(code.replace("true", "false"), property))).isEmpty();
        assertThat(disabled.checkContext(context(code.replace("jakarta.persistence", "internal"), property))).isEmpty();
    }

    @Test
    public void anExternallyOwnedSessionDoesNotProveTheAbsenceOfATransaction() {
        JpaWriteWithoutTransactionRule write = new JpaWriteWithoutTransactionRule();
        assertThat(RuleTests.lines(write, PRODUCT)).isEmpty();
        assertThat(RuleTests.checkProject(new EntityChangeWithoutSaveRule(), Map.of("Product.java", PRODUCT))).isEmpty();
        String closed = PRODUCT.replace("session.flush();", "session.beginTransaction().commit(); session.flush();");
        assertThat(RuleTests.lines(write, closed)).hasSize(1);
        assertThat(RuleTests.lines(write, PRODUCT.replace("Session session", "EntityManager session"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "REACTIVE"})
    public void openInViewDefaultRequiresAServletApplication(String type) {
        ConfigProperty jpa = new ConfigProperty(SPRING + QUERY, "false", 1);
        OpenInViewRule rule = new OpenInViewRule();
        assertThat(rule.checkContext(context(PRODUCT, jpa))).hasSize(1);
        assertThat(rule.checkContext(context(PRODUCT, jpa, new ConfigProperty("spring.main.web-application-type", type, 2)))).isEmpty();
    }

    private static ScanContext context(String code, ConfigProperty... settings) {
        ConfigFile file = new ConfigFile(Path.of("src/main/resources/application.properties"), List.of(settings));
        return new ScanContext(Path.of("."), RuleTests.project(Map.of("Product.java", code)), List.of(file), List.of());
    }
}
