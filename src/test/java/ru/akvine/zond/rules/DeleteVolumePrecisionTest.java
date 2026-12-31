package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.DeleteOneByOneRule;
import ru.akvine.zond.rules.support.DerivedQueries;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class DeleteVolumePrecisionTest {
    private static final String PROGRAM = """
            import java.util.*;
            import java.util.function.*;
            import jakarta.persistence.*;
            import org.springframework.data.jpa.repository.*;
            @Entity
            @Table(name="rows_data", uniqueConstraints=@UniqueConstraint(name="uq_business", columnNames={"org_id","code"}))
            class Entry {
                @Id Long id;
                @Column(nullable=false, unique=true) String username;
                @Column(nullable=false,name="org_id") Integer region;
                @Column(nullable=false) String code;
                @Column(unique=true) String nickname;
            }
            interface Catalog extends JpaRepository<Entry,Long> {
                %s
            }
            class Job {
                Catalog repo;
                public void run(List<Long> ids,List<Entry> items){
                    %s
                }
                %s
            }
            """;

    public static List<Violation> scan(String declaration, String code) {
        String helper = code.contains("cleanup(") ? "public void cleanup(Iterable<Long> keys){repo.deleteAllById(keys);}" : "";
        return RuleTests.check(new DeleteOneByOneRule(), PROGRAM.formatted(declaration, code, helper));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "repo.deleteAll();",
            "repo.deleteAllById(ids);",
            "repo.deleteAll(items);",
            "List<Entry[]> chunks=parts();repo.deleteAll(List.of(chunks.getFirst()));",
            "repo.deleteAllById(new ArrayList<>(ids));",
            "List<Long> all=new ArrayList<>(List.of(1L));all.addAll(ids);repo.deleteAllById(all);",
            "Optional.of(ids).ifPresent(repo::deleteAllById);",
            "Consumer<List<Long>> remove=repo::deleteAllById;Consumer<List<Long>> alias=remove;alias.accept(ids);",
            "Runnable remove=repo::deleteAll;remove.run();",
            "Runnable remove=()->repo.deleteAll(items);remove.run();",
            "cleanup(ids);",
            "cleanup(List.of(1L));cleanup(ids);"
    })
    public void detectsIterationWithinOneMethodCall(String body) {
        assertThat(scan("", body)).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("по одной", "@PreRemove", "каскады"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "repo.deleteAllByIdInBatch(ids);",
            "repo.deleteAllInBatch(items);",
            "repo.deleteAllById(Collections.singleton(1L));",
            "repo.deleteAllById(ids.stream().limit(1).toList());",
            "repo.deleteAll(List.of(items.getFirst()));",
            "if(ids.size()<2){repo.deleteAllById(ids);}",
            "if(ids.size()>1){return;}repo.deleteAllById(ids);",
            "repo.deleteAllById(Set.copyOf(ids.subList(0,1)));",
            "Runnable remove=repo::deleteAll;",
            "Runnable remove=()->repo.deleteAll(items);",
            "Consumer<List<Long>> remove=repo::deleteAllById;remove.accept(List.of(1L));",
            "Optional.of(ids.subList(0,1)).ifPresent(repo::deleteAllById);",
            "cleanup(List.of(1L));"
    })
    public void skipsBulkStatementSmallSetAndUnusedCallbacks(String body) {
        assertThat(scan("", body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "long deleteByUsername(String login);",
            "long deleteByRegionAndCode(int org,String code);",
            "long removeByCodeAndRegion(String code,int org);",
            "long removeByIdOrderByRegionDesc(Long key);",
            "long deleteAllByUsernameAndRegionGreaterThan(String login,int org);",
            "long deleteByUsernameOrId(String login,Long key);",
            "@Modifying @Query(\"delete from Entry e where e.region=:org\") int deleteByRegion(int org);",
            "default void deleteByRegion(int org){deleteAllInBatch();}"
    })
    public void recognizesUniqueKeyOnEveryPathAndUserImplementation(String method) {
        assertThat(scan(method, "")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "long deleteByUsernameIgnoreCase(String login);",
            "long deleteByUsernameAndCodeAllIgnoringCase(String login,String code);",
            "long deleteByUsernameStartingWith(String prefix);",
            "long removeByIdOrRegion(Long key,int org);",
            "long deleteAllByRegionOrderById(int org);",
            "long deleteByRegionOrderById(int org);",
            "long deleteByIdNotIn(Collection<Long> excluded);",
            "long deleteByNicknameIsNull();"
    })
    public void keepsRangePartialKeyDisjunctionAndNull(String method) {
        assertThat(scan(method, "")).hasSize(1);
    }

    @Test
    public void usesActualValuesIncludingNullAndSizeOfInClause() {
        String byNickname = "long deleteByNickname(String value);";
        assertThat(scan(byNickname, "repo.deleteByNickname(\"one\");")).isEmpty();
        assertThat(scan(byNickname, "repo.deleteByNickname((String)null);")).hasSize(1);
        String byKeys = "long deleteByIdIn(List<Long> keys);";
        assertThat(scan(byKeys, "repo.deleteByIdIn(List.of(1L));")).isEmpty();
        assertThat(scan(byKeys, "repo.deleteByIdIn(ids);")).hasSize(1);
    }

    @Test
    public void separatesConditionsFromSortForAllDerivedActions() {
        for (String action : List.of("delete", "remove", "find", "findAll", "exists", "count", "get", "stream")) {
            String method = action + "ByRegionOrderByIdDesc";
            assertThat(DerivedQueries.parse(method).orElseThrow().parts())
                    .extracting(DerivedQueries.Part::property).containsExactly("region");
            assertThat(DerivedQueries.branches(method).getFirst().getFirst().part().property()).isEqualTo("region");
        }
    }

    @Test
    public void usesDeclaredKeysAndExcludesPartialIndex(@TempDir Path root) throws Exception {
        String program = PROGRAM.formatted("long deleteByRegion(int value); long deleteByCode(String value);", "", "");
        List<Violation> findings = new ProjectFixture(root)
                .source("Job.java", program)
                .write("src/main/resources/db/migration/V1__schema.sql", """
                        create table rows_data(id bigint primary key, org_id int not null, code varchar(40) not null);
                        create unique index uq_region on rows_data(org_id);
                        create unique index uq_code on rows_data(code) where org_id>10;
                        """)
                .check(new DeleteOneByOneRule());
        assertThat(findings).singleElement().satisfies(finding -> assertThat(finding.message()).contains("deleteByCode"));
    }
}
