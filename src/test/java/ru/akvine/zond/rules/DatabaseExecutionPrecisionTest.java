package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.DatabaseExecution;
import ru.akvine.zond.rules.support.MethodEffects;
import ru.akvine.zond.rules.support.SideEffects;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class DatabaseExecutionPrecisionTest {
    @Test
    public void namedQueryPreparedStatementAndJdbcClientHaveOneExecutionPerChain() {
        String body = """
                class Storage {
                    EntityManager em;
                    JdbcClient jdbc;
                    Connection connection;
                    public void fetch(List<Integer> ids) {
                        for (int id : ids) {
                            em.createNamedQuery("ordersById").setParameter("id", id).setMaxResults(2).getResultList();
                            em.createQuery("from Item").setFirstResult(id);
                            jdbc.sql("select x from t where id = ?").param(id).query(Long.class).single();
                            jdbc.sql("select x from t").query(Integer.class);
                            connection.prepareStatement("select x from t").executeQuery();
                            connection.prepareStatement("select 1");
                        }
                    }
                }
                """;
        List<SourceFile> project = RuleTests.project(Map.of("Storage.java", body));
        assertThat(project.getFirst().nodesOf(MethodCallExpr.class).stream().filter(DatabaseExecution::executes))
                .extracting(MethodCallExpr::getNameAsString).containsExactly("getResultList", "single", "executeQuery");
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), body)).containsExactly(7, 9, 11);
    }

    @Test
    public void namesOnUnrelatedTypesAreNotCommands() {
        String body = """
                class Tasks {
                    Session session;
                    PreparedStatement statement;
                    Query query;
                    Pipeline pipeline;
                    public void prepare() {
                        session.executeBatch();
                        statement.find("text");
                        query.flush();
                        pipeline.sql("select x").query(String.class).list();
                    }
                }
                """;
        List<SourceFile> project = RuleTests.project(Map.of("Tasks.java", body));
        assertThat(project.getFirst().nodesOf(MethodCallExpr.class)).noneMatch(DatabaseExecution::executes);
    }

    @Test
    public void knownDatabaseGetterHasAnIoEffectEvenWithNoArguments() {
        List<SourceFile> project = RuleTests.project(Map.of("Report.java", """
                class Report {
                    TypedQuery<Long> query;
                    public long getCount() { return query.getSingleResult(); }
                    public int getYear() { return 2026; }
                }
                """));
        List<MethodDeclaration> methods = project.getFirst().nodesOf(MethodDeclaration.class);
        MethodEffects effects = CallGraph.of(project).operations().effects();
        SideEffects purity = SideEffects.of(project);
        assertThat(effects.of(methods.getFirst())).containsExactly(MethodEffects.Effect.DATABASE);
        assertThat(purity.isPure(methods.getFirst())).isFalse();
        assertThat(effects.of(methods.getLast())).isEmpty();
        assertThat(purity.isPure(methods.getLast())).isTrue();
    }

    @Test
    public void fileOnlyRepositoryAndRealQueryHaveDifferentEffects() {
        String body = """
                @Repository class UserRepository {
                    JdbcTemplate jdbc;
                    public String readFile(Path file) { return Files.readString(file); }
                    public int load(long id) { return jdbc.queryForObject("SELECT amount FROM t WHERE id=?", Integer.class, id); }
                }
                class Export {
                    UserRepository repository;
                    public void run(List<Long> ids, Path file) {
                        for (Long id : ids) {
                            repository.readFile(file);
                            repository.load(id);
                        }
                    }
                }
                """;
        List<SourceFile> project = RuleTests.project(Map.of("Export.java", body));
        MethodEffects effects = CallGraph.of(project).operations().effects();
        List<MethodDeclaration> methods = project.getFirst().nodesOf(MethodDeclaration.class);
        assertThat(effects.of(methods.getFirst())).containsExactly(MethodEffects.Effect.FILE);
        assertThat(effects.mayAccessDatabase(List.of(methods.getFirst()))).isFalse();
        assertThat(effects.mayAccessDatabase(List.of(methods.get(1)))).isTrue();
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), body)).containsExactly(11);
    }

    @Test
    public void fixedTestDataAndAssertionsAreDifferentFromAnUnboundedQueryLoop() {
        String source = """
                class StorageTest {
                    JdbcTemplate jdbc;
                    @Test public void examples() {
                        for (int id : List.of(1, 2, 3)) {
                            jdbc.update("update t set state = 1 where id=?", id);
                        }
                    }
                    @ParameterizedTest public void load(List<Integer> ids) {
                        for (int id : ids) {
                            jdbc.update("update t set state = 2 where id=?", id);
                            assertEquals(1, jdbc.update("update t set state = 3 where id=?", id));
                            for (int code : List.of(1, 2)) {
                                jdbc.update("update t set state = ? where id=?", code, id);
                            }
                        }
                    }
                }
                """;
        List<Violation> findings = RuleTests.checkProject(new RepositoryCallInLoopRule(),
                Map.of("src/test/java/StorageTest.java", source));
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(10, 11, 13);
        assertThat(findings).filteredOn(item -> item.confidence() == Confidence.SUSPICION)
                .extracting(Violation::line).containsExactly(11);
    }

    @Test
    public void productionKeepsSmallLoopsAndDistinguishesConditionalAndManagedOperations() {
        String source = """
                class Store {
                    EntityManager em;
                    JdbcTemplate jdbc;
                    int remaining;
                    public int reserve() {
                        if (remaining <= 0) {
                            remaining = fetch();
                        }
                        return remaining--;
                    }
                    public int fetch() { return jdbc.queryForObject("select nextval('seq')", Integer.class); }
                    public void saveAll(List<Long> ids) {
                        for (int mode : List.of(1, 2)) {
                            jdbc.update("update t set mode = ?", mode);
                        }
                        for (Long id : ids) {
                            reserve();
                            Row managed = em.find(Row.class, id);
                            em.merge(managed);
                        }
                    }
                }
                """;
        List<Violation> findings = RuleTests.checkProject(new RepositoryCallInLoopRule(),
                Map.of("src/main/java/Store.java", source));
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(14, 17, 18, 19);
        assertThat(findings).filteredOn(item -> item.line() == 17).singleElement().satisfies(item -> {
            assertThat(item.confidence()).isNotEqualTo(Confidence.CONFIRMED);
            assertThat(item.message()).contains("ветвления");
        });
        assertThat(findings).filteredOn(item -> item.line() == 19).singleElement().satisfies(item -> {
            assertThat(item.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(item.message()).contains("flush");
        });
    }

    @Test
    public void repeatCountIsReportedOnlyWhenKnownAtTheOperation() {
        List<Violation> findings = RuleTests.checkProject(new RepositoryCallInLoopRule(), Map.of("Fetch.java", """
                class Fetch {
                    OrderRepository repo;
                    public void fetch(List<Integer> ids) {
                        for (int i = 3; i >= 1; i--) {
                            repo.findById(i);
                        }
                        ids.stream().limit(12).map(repo::findById).toList();
                        ids.stream().map(repo::findById).limit(4).toList();
                        for (int id : new int[]{3, 5, 7, 9}) {
                            repo.findById(id);
                        }
                        for (int i = 0; i < 10; i++) {
                            if (retry()) {
                                i--;
                            }
                            repo.findById(i);
                        }
                    }
                }
                """));
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(5, 7, 8, 10, 16);
        assertThat(findings).filteredOn(item -> item.line() == 5).singleElement()
                .extracting(Violation::message).asString().contains("за проход — 3");
        assertThat(findings).filteredOn(item -> item.line() == 7).singleElement()
                .extracting(Violation::message).asString().contains("за проход — 12");
        assertThat(findings).filteredOn(item -> item.line() == 10).singleElement()
                .extracting(Violation::message).asString().contains("за проход — 4");
        assertThat(findings).filteredOn(item -> item.line() == 8 || item.line() == 16)
                .allSatisfy(item -> assertThat(item.message()).doesNotContain("граница числа элементов"));
    }

    @Test
    public void repeatedUnknownBranchesAndMutualRecursionStayBoundedAndPreserveIo() {
        StringBuilder source = new StringBuilder("class Storage { JdbcTemplate jdbc; Path file;");
        for (int i = 0; i < 24; i++) {
            source.append("private void level").append(i).append("() {")
                    .append(("level" + (i + 1) + "();").repeat(12)).append("}");
        }
        source.append("""
                    private void level24() { readFile(); }
                    private void readFile() { Files.readString(file); query(); }
                    private void query() { jdbc.update("update inventory set seen = 1"); readFile(); }
                }
                """);
        List<SourceFile> project = RuleTests.project(Map.of("Storage.java", source.toString()));
        List<MethodDeclaration> methods = project.getFirst().nodesOf(MethodDeclaration.class);
        MethodEffects effects = CallGraph.of(project).operations().effects();
        for (MethodDeclaration method : List.of(methods.getFirst(), methods.getLast(),
                methods.get(methods.size() - 2), methods.getFirst())) {
            assertThat(effects.of(method)).containsExactlyInAnyOrder(
                    MethodEffects.Effect.DATABASE, MethodEffects.Effect.FILE, MethodEffects.Effect.UNKNOWN);
        }
    }

    @Test
    public void deepFormattingChainIsIndependentOfTheFirstQueriedMethod() {
        StringBuilder source = new StringBuilder("class Formatter {");
        for (int i = 0; i < 32; i++) {
            source.append("private String format").append(i).append("(int value) { return format")
                    .append(i + 1).append("(value); }");
        }
        source.append("private String format32(int value) { return Integer.toString(value); } }");
        for (boolean warm : List.of(true, false)) {
            List<SourceFile> project = RuleTests.project(Map.of("Formatter.java", source.toString()));
            List<MethodDeclaration> methods = project.getFirst().nodesOf(MethodDeclaration.class);
            MethodEffects effects = CallGraph.of(project).operations().effects();
            if (warm) {
                for (MethodDeclaration method : methods.reversed()) {
                    assertThat(effects.of(method)).isEmpty();
                }
            }
            assertThat(effects.of(methods.getFirst())).isEmpty();
        }
    }
}
