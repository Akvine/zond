package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.BulkUpdateWithoutVersionRule;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class BulkVersionPrecisionTest {
    private static final BulkUpdateWithoutVersionRule RULE = new BulkUpdateWithoutVersionRule();
    private static final String SCHEMA = """
            import jakarta.persistence.*;
            import org.springframework.data.jpa.repository.NativeQuery;
            @MappedSuperclass
            class Base {
                @Version @Column(name="original_stamp") public long revision;
            }
            @Entity @Table(name="docs", schema="books")
            @AttributeOverride(name="revision", column=@Column(name="stamp"))
            class Document extends Base {
                @Id public long id;
                public String title;
                public int qty;
            }
            interface Repository {
                @NativeQuery("SQL")
                int modify();
            }
            """;

    public record Assignment(String expression, boolean permitsStaleWrite) {
    }

    public static Stream<Assignment> assignments() {
        return Stream.of(
                new Assignment("title='next'", true),
                new Assignment("title='next', stamp=stamp+1", false),
                new Assignment("title='next', stamp=(t.stamp)+0", true),
                new Assignment("title='next', stamp=0+t.stamp", true),
                new Assignment("title='next', stamp=1+t.stamp", false),
                new Assignment("title='next', stamp=((stamp-0)*1)", true),
                new Assignment("title='next', stamp=stamp/1", true),
                new Assignment("title='next', stamp=stamp*2", false),
                new Assignment("title='next', stamp=case when id>0 then stamp else t.stamp end", true),
                new Assignment("title='next', stamp=case when id>0 then stamp+1 else t.stamp end", false),
                new Assignment("title='next', stamp=coalesce(stamp,t.stamp)", true),
                new Assignment("title='next', stamp=coalesce(stamp+2,t.stamp)", false),
                new Assignment("(title,stamp)=('next',stamp)", true),
                new Assignment("(stamp,title)=(t.stamp+1,'next')", false),
                new Assignment("(title,qty)=('next',2)", true),
                new Assignment("(title,qty)=('next',2), stamp=stamp+1", false));
    }

    @ParameterizedTest
    @MethodSource("assignments")
    public void verifiesOptimisticUpdateWithH2(Assignment assignment) throws SQLException {
        String sql = "update books.docs t set " + assignment.expression() + " where t.id=1 and t.stamp=9";
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:;MODE=PostgreSQL");
             Statement statement = db.createStatement()) {
            statement.execute("create schema books");
            statement.execute("create table books.docs(id int primary key, title varchar(60), stamp bigint not null, qty int)");
            statement.execute("insert into books.docs values (1,'old',9,0)");
            long observed;
            try (ResultSet result = statement.executeQuery("select stamp from books.docs where id=1")) {
                assertThat(result.next()).isTrue();
                observed = result.getLong(1);
            }
            assertThat(statement.executeUpdate(sql)).isEqualTo(1);
            int changed = statement.executeUpdate("update books.docs set title='stale', stamp=stamp+1 where id=1 and stamp=" + observed);
            assertThat(changed == 1).isEqualTo(assignment.permitsStaleWrite());
        }
        assertThat(check(sql)).hasSize(assignment.permitsStaleWrite() ? 1 : 0);
    }

    public static List<Integer> check(String sql) {
        return RuleTests.lines(RULE, SCHEMA.replace("SQL", sql));
    }

    @Test
    public void doesNotBorrowTheVersionFromAnotherSchema() {
        String body = SCHEMA.replace("interface Repository", """
                @Entity @Table(name="docs", schema="other")
                class Unversioned { @Id public long id; public String title; }
                interface Repository""");
        assertThat(RuleTests.lines(RULE, body.replace("SQL", "update docs set title='x'"))).isEmpty();
        assertThat(RuleTests.lines(RULE, body.replace("SQL", "update other.docs set title='x'"))).isEmpty();
        assertThat(RuleTests.lines(RULE, body.replace("SQL", "update books.docs set title='x'"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "update unrelated.docs set title='x'",
            "update books.docs d set title='x', stamp=b.stamp from backups b where b.id=d.id",
            "update books.docs d set stamp=(select b.stamp from backups b where b.id=d.id)",
            "update books.docs set (title,stamp)=(select title,stamp from backups)",
            "update books.docs set title='x', stamp=nextval('v')",
            "update books.docs set title='x'; update books.docs set stamp=stamp+1"
    })
    public void skipsOtherMappingsExternalValuesAndIncompleteShapes(String sql) {
        assertThat(check(sql)).isEmpty();
    }

    @Test
    public void cteSearchesOnlyTheOuterAssignmentList() {
        String prefix = "with batch as (select id, stamp+1 from books.docs where title='update') ";
        assertThat(check(prefix + "update books.docs as d set title='stamp+1' where d.id in (select id from batch)"))
                .hasSize(1);
        assertThat(check(prefix + "update books.docs as d set stamp=d.stamp+1 where d.id in (select id from batch)"))
                .isEmpty();
    }

    @Test
    public void resolvesGroupedOverridesAndPropertyAccess() {
        String body = SCHEMA.replace("@AttributeOverride(name=", "@AttributeOverrides({@AttributeOverride(name=")
                .replace("@Column(name=\"stamp\"))", "@Column(name=\"stamp\"))})")
                .replace("@Version @Column(name=\"original_stamp\") public long revision;",
                        "@Version @Column(name=\"original_stamp\") public long getRevision() { return revision; } private long revision;");
        assertThat(RuleTests.lines(RULE, body.replace("SQL", "update books.docs set title='x', stamp=stamp+1")))
                .isEmpty();
        assertThat(RuleTests.lines(RULE, body.replace("SQL", "update books.docs set title='x'"))).hasSize(1);
    }
}
