package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.JpqlProjectionConstructorRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class JpqlProjectionPrecisionTest {
    public List<Violation> check(String model, String code) {
        ScanContext context = new ScanContext(Path.of("."), RuleTests.project(Map.of(
                "shop/Dto.java", "package shop;\n" + model,
                "read/Orders.java", "package read;\n" + code)), List.of(), List.of());
        return new JpqlProjectionConstructorRule().checkContext(context);
    }

    @Test
    public void verifiesRecordArityAndNestedFunctionArgumentsInRepositoryAndDao() {
        List<Violation> issues = check("public record Dto(long id, String label) {}", """
                interface Orders {
                    @Query("select new shop.Dto(o.id, coalesce(o.name, 'a,b')) from Order o")
                    List<Dto> valid();
                    @Query("SELECT DISTINCT NEW shop.Dto(coalesce(o.id, 0)) from Order o")
                    List<Dto> missing();
                }
                class OrderDao {
                    EntityManager em;
                    public void load() {
                        em.createQuery("select new shop.Dto(o.id, null) from Order o");
                        em.createQuery("select new shop.Dto(o.id, concat(o.a, ',', o.b), o.code) from Order o");
                    }
                }
                """);

        assertThat(issues).extracting(Violation::line).containsExactly(5, 12);
        assertThat(issues).extracting(Violation::message).satisfiesExactly(
                message -> assertThat(message).contains("shop.Dto", "аргументов 1", "[2]"),
                message -> assertThat(message).contains("shop.Dto", "аргументов 3", "[2]"));
    }

    @Test
    public void includesOverloadedExplicitAndImplicitConstructors() {
        List<Violation> issues = check("""
                public class Dto {
                    public Dto(long id) {}
                    public Dto(long id, String name) {}
                }
                class Empty {}
                record Report(Dto dto, long count) {
                    public Report(Dto dto) { this(dto, 0L); }
                }
                """, """
                import shop.Dto;
                interface Orders {
                    @Query("select new Dto(o.id, o.name) from Order o") List<Dto> full();
                    @Query("select new shop.Report(new shop.Dto(o.id, o.name)) from Order o") List<Report> shorter();
                    @Query("select new shop.Report(new shop.Dto(o.id, o.name), count(o)) from Order o") List<Report> all();
                    @Query("select new shop.Empty(o.id) from Order o") List<Empty> invalid();
                    @Query("select new Dto(o.id, o.name, o.value) from Order o") List<Dto> extra();
                }
                """);
        assertThat(issues).extracting(Violation::line).containsExactly(7, 8);
    }

    @Test
    public void excludesNonJpaUnknownGeneratedVarargsAndNamedInjections() {
        assertThat(check("""
                @lombok.AllArgsConstructor class Dto { long id; String name; }
                class Args { public Args(String... args) {} }
                record Values(String... labels) {}
                class Bean { String name; }
                """, """
                interface Orders {
                    @Query("select new shop.Dto(o.id) from Order o") List<Dto> generated();
                    @Query("select new other.Dto(o.id) from Order o") List<Dto> external();
                    @Query("select new shop.Args(o.name, o.title) from Order o") List<Args> varargs();
                    @Query("select new shop.Values(o.name, o.title) from Order o") List<Values> recordArgs();
                    @Query("select new shop.Bean(o.name as name) from Order o") List<Bean> setter();
                    @NativeQuery("select new shop.Bean(o.name) from orders o") List<Bean> sql();
                    @Query("select 'new shop.Bean(o.name)' from Order o /* new shop.Bean(o.id) */") List<String> text();
                    @Query("select new map(o.id, o.name) from Order o") List<Map> map();
                }
                """)).isEmpty();
    }

    @Test
    public void checksEntityAndAggregateTypesOnlyWhenEveryOverloadIsIncompatible() {
        List<Violation> issues = check("""
                record Item(String title, long count) {}
                record NumberOnly(long count) {}
                class Both {
                    public Both(String name) {}
                    public Both(Long id) {}
                }
                """, """
                @Entity class Bill { Long id; String displayName; }
                interface Queries {
                    @Query("select new shop.Item(b.displayName, count(b)) from Bill b") List<Item> valid();
                    @Query("select new shop.Item(b.id, b.displayName) from Bill b") List<Item> reversed();
                    @Query("select new shop.Both(b.id) from Bill b") List<Both> overload();
                    @Query("select new shop.NumberOnly('text') from Bill b") List<NumberOnly> wrongLiteral();
                    @Query("select new shop.NumberOnly(custom(b.id)) from Bill b") List<NumberOnly> unknown();
                    @Query("select new shop.NumberOnly(null) from Bill b") List<NumberOnly> nullPrimitive();
                    @Query("select new shop.Item(count(b), b.id) from Bill b") List<Item> wrongCount();
                }
                """);
        assertThat(issues).extracting(Violation::line).containsExactly(5, 7, 9, 10);
        assertThat(issues).allSatisfy(issue -> assertThat(issue.message()).contains("аргумент 1"));
    }
}
