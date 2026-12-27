package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.DetachedChangeBeforeFlushRule;
import ru.akvine.zond.rules.logical.DiscardedManagedChangeRule;
import ru.akvine.zond.rules.logical.EntityManagerClearBeforeFlushRule;
import ru.akvine.zond.rules.logical.EntityRefreshLosesChangesRule;
import ru.akvine.zond.rules.logical.HibernateReadOnlyCacheWriteRule;
import ru.akvine.zond.rules.logical.HibernateReadOnlyEntityChangeRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ManagedEntityTrackingPrecisionTest {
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
                public static void adjust(Session session) {
                    %s
                    Product row = session.find(Product.class, 1L);
                    Product alias = row;
                    %s
                    alias.setPrice(42);
                    %s
                    session.flush();
                }
            }
            """;
    private static final String OTHER = "Product other = session.find(Product.class, 2L);";
    private static final String DEFAULT = "session.setDefaultReadOnly(true);";
    private static final String READ = "session.setReadOnly(row, true);";
    private static final String WRITE = "session.setReadOnly(row, false);";
    private final HibernateReadOnlyEntityChangeRule ignored = new HibernateReadOnlyEntityChangeRule();
    private final HibernateReadOnlyCacheWriteRule cache = new HibernateReadOnlyCacheWriteRule();
    private final DetachedChangeBeforeFlushRule detached = new DetachedChangeBeforeFlushRule();

    @Test
    public void defaultAppliesToTheFirstLoadOfThisRowInTheCurrentSession() {
        checkReadMode(PRODUCT.formatted(DEFAULT, "", ""), true);
        checkReadMode(PRODUCT.formatted("", DEFAULT, ""), false);
        checkReadMode(PRODUCT.formatted(DEFAULT, "session.setDefaultReadOnly(false);", ""), true);
        checkReadMode(PRODUCT.formatted(DEFAULT + "session.setDefaultReadOnly(false);", "", ""), false);
        checkReadMode(PRODUCT.formatted(DEFAULT, WRITE, ""), false);
        String first = "Product first = session.find(Product.class, 1L);";
        checkReadMode(PRODUCT.formatted(first + DEFAULT, "", ""), false);
        checkReadMode(PRODUCT.formatted(first + DEFAULT + "session.clear();", "", ""), true);
        checkReadMode(PRODUCT.formatted(first + "session.setReadOnly(first, true);", "", ""), true);
    }

    @Test
    public void switchingBackToWriteDoesNotRestoreThePreviousSnapshot() {
        checkReadMode(PRODUCT.formatted("", READ + WRITE, ""), false);
        checkReadMode(PRODUCT.formatted("", READ, WRITE), true);
        checkReadMode(PRODUCT.formatted("", "", READ), true);
        checkReadMode(PRODUCT.formatted("", "", READ + WRITE), true);
        checkReadMode(PRODUCT.formatted("", "", "session.flush();" + READ), false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"session.setReadOnly(alias, true);", "Session other = session; other.setReadOnly(row, true);",
            "final boolean immutable = true; session.setReadOnly(row, immutable);"})
    public void tracksStableReferencesAndConstants(String setup) {
        checkReadMode(PRODUCT.formatted("", setup, ""), true);
    }

    @Test
    public void changingADifferentEntityOrSessionDoesNotAffectTheUpdate() {
        checkReadMode(PRODUCT.formatted("", OTHER + "session.setReadOnly(other, true);", ""), false);
        checkReadMode(PRODUCT.formatted("", OTHER + "session.detach(other);", ""), false);
        checkReadMode(PRODUCT.formatted("", OTHER, "session.refresh(other);"), false);
        checkReadMode(PRODUCT.formatted("", "session.refresh(alias);", ""), false);
        checkReadMode(PRODUCT.formatted("different.setDefaultReadOnly(true);", "", "")
                .replace("Session session)", "Session session, Session different)"), false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"session.detach(row);", "session.evict(alias);", "session.clear();"})
    public void distinguishesChangingADetachedObjectFromDroppingPendingChanges(String action) {
        String before = PRODUCT.formatted("", action, "");
        assertThat(RuleTests.lines(detached, before)).hasSize(1);
        assertThat(RuleTests.lines(cache, before)).isEmpty();
        assertThat(RuleTests.lines(ignored, before)).isEmpty();
        assertThat(RuleTests.lines(detached, before.replace("session.flush();", "session.merge(row); session.flush();"))).isEmpty();
        String after = PRODUCT.formatted("", "", action);
        assertThat(RuleTests.lines(detached, after)).isEmpty();
        assertThat(RuleTests.lines(cache, after)).isEmpty();
        Rule lost = action.contains("clear") ? new EntityManagerClearBeforeFlushRule() : new DiscardedManagedChangeRule();
        assertThat(RuleTests.lines(lost, after)).hasSize(1);
    }

    @Test
    public void refreshDiscardsTheChangeBeforeItCouldReachTheCache() {
        String refresh = PRODUCT.formatted("", "", "session.refresh(alias);");
        assertThat(RuleTests.lines(new EntityRefreshLosesChangesRule(), refresh)).hasSize(1);
        assertThat(RuleTests.lines(cache, refresh)).isEmpty();
        assertThat(RuleTests.lines(ignored, refresh)).isEmpty();
        String unknown = PRODUCT.formatted("", "if (row.price == 0) { " + READ + " }", "");
        assertThat(RuleTests.lines(cache, unknown)).isEmpty();
        assertThat(RuleTests.lines(ignored, unknown)).isEmpty();
        String external = PRODUCT.formatted("", READ, "").replace("org.hibernate.Session", "example.Session");
        assertThat(RuleTests.lines(ignored, external)).isEmpty();
    }

    private void checkReadMode(String source, boolean skipped) {
        assertThat(RuleTests.lines(ignored, source)).as(source).hasSize(skipped ? 1 : 0);
        assertThat(RuleTests.lines(cache, source)).as(source).hasSize(skipped ? 0 : 1);
        String writable = source.replace("READ_ONLY", "READ_WRITE");
        assertThat(RuleTests.lines(ignored, writable)).hasSize(skipped ? 1 : 0);
        assertThat(RuleTests.lines(cache, writable)).isEmpty();
    }
}
