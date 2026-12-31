package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.PersistenceContextGrowthRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class PersistenceRetentionPrecisionTest {
    private static final String PROGRAM = """
            import java.util.*;
            import java.util.stream.*;
            import java.util.function.*;
            import jakarta.persistence.*;
            import org.springframework.data.domain.*;
            import org.springframework.data.jpa.repository.*;
            import org.springframework.transaction.annotation.Transactional;
            @Entity class Entry {
                @Id Long id;
                public Long getId() { return id; }
            }
            interface Catalog extends JpaRepository<Entry,Long> {
                @Query("select o from Entry o where o.name='private-data'") Stream<Entry> readAll();
                @Query("select o.name from Entry o") Stream<String> streamNames();
                @Query("select o from Entry o where o.id>:key order by o.id") List<Entry> next(long key, Pageable request);
            }
            class Job {
                Catalog repo;
                EntityManager em;
                EntityManager other;
                @Transactional(readOnly=true)
                public void run(int n) {
                    %s
                }
                public List<Entry> load(Catalog source, int ignored, int number) {
                    return source.findAll(PageRequest.of(number, 2)).getContent();
                }
                public List<Entry> released(EntityManager db, int number) {
                    List<Entry> result = db.createQuery("from Entry", Entry.class)
                            .setFirstResult(number*2).setMaxResults(2).getResultList();
                    result.forEach(db::detach);
                    return result;
                }
                public Stream<Entry> open(EntityManager db) {
                    return db.createQuery("from Entry", Entry.class).getResultStream();
                }
                public void release(EntityManager db, Entry item) { db.detach(item); }
                public void closeAll(Stream<Entry> rows, EntityManager db) { rows.forEach(db::detach); }
            }
            """;

    public static List<Violation> scan(String code) {
        return RuleTests.check(new PersistenceContextGrowthRule(), PROGRAM.formatted(code));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.forEach(row->use(row.getId()));",
            "rows.forEach(row->em.flush());",
            "rows.forEach(row->use(row)); em.clear();",
            "rows.forEach(row->{ Runnable delayed=em::clear; });",
            "rows.forEach(row->{ Runnable delayed=()->em.clear(); });",
            "rows.forEach(row->release(other,row));",
            "rows.map(Entry::getId).toList();",
            "rows.sorted(Comparator.comparing(Entry::getId)).limit(1).toList();",
            "rows.filter(row->row.getId()==n).findFirst();",
            "rows.skip(n).findFirst();",
            "rows.sorted(Comparator.comparing(Entry::getId)).forEach(em::detach);"
    })
    public void detectsRowsReadBeforeShortCircuitOrLateCleanup(String body) {
        List<Violation> findings = scan("try(Stream<Entry> rows=open(em)){" + body + "}");
        assertThat(findings).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("Потоковое чтение", "flush").doesNotContain("from Entry", "private-data");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.findFirst();",
            "rows.filter(Objects::nonNull).findFirst();",
            "rows.limit(2).sorted(Comparator.comparing(Entry::getId)).count();",
            "rows.map(Entry::getId);",
            "rows.peek(row->em.clear()).toList();",
            "rows.map(Function.identity()).forEach(em::detach);",
            "rows.map(row->row).forEach(em::detach);",
            "Stream<Entry> current=rows;current.forEach(row->{Entry e=row;em.detach(e);});",
            "rows.forEach(row->release(em,row));",
            "rows.forEach(row->em.unwrap(org.hibernate.Session.class).evict(row));",
            "int[] seen={0};rows.forEach(row->{if(++seen[0]%50==0){em.clear();}});",
            "closeAll(rows,em);"
    })
    public void followsCleanupInCurrentContextAndActualDemand(String body) {
        assertThat(scan("try(Stream<Entry> rows=open(em)){" + body + "}")).isEmpty();
    }

    @Test
    public void distinguishesProjectionFromEntityAndPeriodicFromDataDependentCondition() {
        assertThat(scan("repo.streamNames().toList();")).isEmpty();
        assertThat(scan("repo.readAll().forEach(row->{if(row.getId()%50==0){em.clear();}});"))
                .singleElement().satisfies(finding -> {
                    assertThat(finding.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
                    assertThat(finding.message()).contains("зависит от условия").doesNotContain("private-data");
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "List<Entry> rows=repo.next(last,PageRequest.ofSize(2));last=rows.getLast().getId();",
            "List<Entry> rows=repo.next(last,PageRequest.ofSize(2));Entry tail=rows.get(rows.size()-1);last=tail.getId();",
            "Page<Entry> rows=repo.findAll(request);request=rows.nextPageable();",
            "repo.findAll(request);request=request.next();",
            "List<Entry> chunk=load(repo,0,i);",
            "List<Entry> chunk=load(repo,0,i); if(i==1){em.clear();}",
            "q.setFirstResult(0); q.setFirstResult(2*i);q.getResultList();",
            "q.setFirstResult(2*i);q.getResultList();other.clear();"
    })
    public void followsMovingPageAndKeysetPosition(String body) {
        assertThat(scan(page(body))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "repo.findAll(request); request=request.first();",
            "repo.findAll(request); request=PageRequest.of(0,2);",
            "List<Entry> rows=repo.next(last,PageRequest.ofSize(2));last=0;",
            "List<Entry> chunk=load(repo,i,0);",
            "List<Entry> chunk=load(repo,0,i);chunk.forEach(em::detach);",
            "List<Entry> chunk=load(repo,0,i);for(Entry row:chunk){em.detach(row);}",
            "List<Entry> chunk=released(em,i);",
            "q.setFirstResult(i*2); q.setFirstResult(0);q.getResultList();",
            "q.setFirstResult(i*2);q.getResultList();if(i%10==0){em.clear();}"
    })
    public void avoidsRepeatedPageDisabledOptionOrActualContextCleanup(String body) {
        assertThat(scan(page(body))).isEmpty();
    }

    public static String page(String body) {
        return """
                long last=0;
                Pageable request=PageRequest.ofSize(2);
                TypedQuery<Entry> q=em.createQuery("from Entry", Entry.class).setMaxResults(2);
                for(int i=0;i<n;i++) {
                    %s
                }
                """.formatted(body);
    }
}
