package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.CustomDeleteParameterCountRule;
import ru.akvine.zond.rules.logical.CustomDeleteParameterOrderRule;
import ru.akvine.zond.rules.logical.DuplicateSoftDeleteColumnRule;
import ru.akvine.zond.rules.logical.SoftDeleteRestrictionRule;
import ru.akvine.zond.rules.logical.UnboundSqlRestrictionRule;

import static org.assertj.core.api.Assertions.assertThat;

public class HibernateDeletePrecisionTest {
    private static final String VERSIONED = """
            import jakarta.persistence.*;
            import org.hibernate.annotations.SQLDelete;
            @MappedSuperclass
            class Base {
                @Id @Column(name="code") public long id;
                @Version @Column(name="counter") public int changes;
            }
            @Entity
            @SQLDelete(sql="update checks set active=false where %s")
            class Check extends Base { public boolean active; }
            """;

    private final CustomDeleteParameterCountRule count = new CustomDeleteParameterCountRule();
    private final CustomDeleteParameterOrderRule order = new CustomDeleteParameterOrderRule();

    @ParameterizedTest
    @ValueSource(strings = {"code=? and counter=?", "(? = code) AND (? = counter)", "c.code = ? and c.counter = ?",
            "code=? and label <> 'it''s ?' and counter=? /* ? */", "code=? and counter=? -- ?",
            "code=? and counter=? and extra= $$?$$", "exists (select 1 from t where c=?) and code=?",
            "code=? and counter=? and json ?? 'x'"})
    public void markersInQuotedTextAreNotBindings(String condition) {
        String body = VERSIONED.formatted(condition);
        assertThat(RuleTests.lines(count, body)).isEmpty();
        assertThat(RuleTests.lines(order, body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"code = ?", "code=51", "code=? and counter=? and rank=?",
            "code=? /* counter=? */", "code=? and label = '?'",
            "code=? and label = ':param?' -- ?"})
    public void resolvesMappedSuperclassAndJdbcPositions(String condition) {
        String body = VERSIONED.formatted(condition);
        assertThat(RuleTests.lines(count, body)).containsExactly(9);
        assertThat(RuleTests.lines(order, body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"counter=? and code=?", "?=counter and ?=code", "(counter=?) AND (code=?)",
            "c.counter = ? and c.code = ?", "code = ? and code = ?"})
    public void detectsPositionalMismatchEvenWhenTheCountIsCorrect(String condition) {
        String body = VERSIONED.formatted(condition);
        assertThat(RuleTests.lines(order, body)).containsExactly(9);
        assertThat(RuleTests.lines(count, body)).isEmpty();
    }

    @Test
    public void avoidsGuessingCompositeOrCustomMappings() {
        String body = VERSIONED.formatted("code=?");
        assertThat(RuleTests.lines(count, body.replace("@Id ", "@EmbeddedId "))).isEmpty();
        assertThat(RuleTests.lines(count, body.replace("@Entity", "@SecondaryTable(name=\"extra\") @Entity"))).isEmpty();
        assertThat(RuleTests.lines(count, body.replace("extends Base", "extends External"))).isEmpty();
        assertThat(RuleTests.lines(count, body.replace("org.hibernate.annotations", "custom.annotations"))).isEmpty();
        assertThat(RuleTests.lines(count, body.replace("sql=", "callable=true, sql="))).isEmpty();
        assertThat(RuleTests.lines(count, body.replace("@Version", "@custom.Version"))).isEmpty();
        assertThat(RuleTests.lines(count, body.replace("@Id", "@custom.Id"))).isEmpty();
        assertThat(RuleTests.lines(count, body.replace("public long id;", "public long getId() { return 1; }"))).hasSize(1);
    }

    @Test
    public void resolvesSqlConstantAndRespectsNumberOfKeyParts() {
        String source = """
                import jakarta.persistence.*;
                import org.hibernate.annotations.SQLDelete;
                class Statements {
                    public static final String REMOVE = "delete from orders where warehouse=? and product=?";
                }
                @Entity @IdClass(Key.class) @SQLDelete(sql=Statements.REMOVE)
                class Order {
                    @Id public long warehouse;
                    @Id public long product;
                }
                """;
        assertThat(RuleTests.lines(count, source)).isEmpty();
        assertThat(RuleTests.lines(count, source.replace("class Order {", "class Order { @Version public long rev;"))).hasSize(1);
    }

    @Test
    public void verifiesTheMeaningAndDirectionOfSoftDeletion() {
        String source = """
                import jakarta.persistence.*;
                import org.hibernate.annotations.*;
                @Entity
                @SQLDelete(sql="update notes set title='x', is_deleted=true where id=?")
                @SQLRestriction("(is_deleted = true)")
                class Note { @Id public long id; public String title; }
                """;
        SoftDeleteRestrictionRule rule = new SoftDeleteRestrictionRule();
        assertThat(RuleTests.lines(rule, source)).containsExactly(5);
        assertThat(RuleTests.lines(rule, source.replace("is_deleted = true", "is_deleted = false"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("is_deleted = true", "not is_deleted"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("is_deleted = true", "is_deleted IS TRUE"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("is_deleted = true", "other = true"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("is_deleted = true", "is_deleted = true AND visible = true"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("is_deleted", "title_empty"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("is_deleted=true", "is_deleted=choose(true)"))).isEmpty();
    }

    @Test
    public void distinguishesFilterParametersFromConstantsCommentsAndPostgresCasts() {
        String source = """
                @Entity
                @SQLRestriction("state = :state")
                class Note {
                    @Id public long id;
                    @Where(clause = "closed=?") public java.util.Set<Item> children;
                    @SQLJoinTableRestriction("status=?1") public java.util.Set<Status> statuses;
                    @SQLRestriction("flag::int=0 /* :arg */ AND text <> ':state?'") public String state;
                }
                """;
        assertThat(RuleTests.lines(new UnboundSqlRestrictionRule(), source)).containsExactly(2, 5, 6);
        assertThat(RuleTests.lines(new UnboundSqlRestrictionRule(),
                source.replace("state = :state", "json ?? 'x'"))).containsExactly(5, 6);
    }

    @Test
    public void honorsIndicatorStrategyAndBothReadOnlyMappingFlags() {
        String source = """
                @Entity @SoftDelete(strategy=SoftDeleteType.ACTIVE)
                class Entry {
                    @Id public long id;
                    @Column(name="active", updatable=false) public boolean enabled;
                }
                """;
        DuplicateSoftDeleteColumnRule rule = new DuplicateSoftDeleteColumnRule();
        assertThat(RuleTests.lines(rule, source)).containsExactly(4);
        assertThat(RuleTests.lines(rule, source.replace("ACTIVE", "DELETED"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("updatable=false", "insertable=false"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("updatable=false", "insertable=false,updatable=false"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("@Column", "@Transient @Column"))).isEmpty();
    }
}
