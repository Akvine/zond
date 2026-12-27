package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.concurrency.LostUpdateRule;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.RepositoryEntities;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class RepositoryDeclarationPrecisionTest {
    @Test
    public void resolvesSpringDataAcrossPackagesAndIntermediateInterfaces() {
        List<SourceFile> project = RuleTests.project(Map.of(
                "Root.java", """
                        package billing;
                        import org.springframework.data.jpa.repository.JpaRepository;
                        public interface Root<T> extends JpaRepository<T, Long> {}
                        """,
                "Ledger.java", "package billing; public interface Ledger extends Root<Invoice> {}",
                "Invoice.java", "package billing; @Entity public class Invoice { int balance; }",
                "Update.java", """
                        package ops;
                        import billing.Ledger;
                        import billing.Invoice;
                        class Update {
                            private Ledger amounts;
                            public void post(long id, List<Invoice> pending) {
                                Invoice row = amounts.findById(id).orElseThrow();
                                row.setBalance(row.getBalance() + 1);
                                amounts.save(row);
                                pending.forEach(amounts::save);
                            }
                        }
                        """));
        SourceFile update = project.stream().filter(s -> s.path().endsWith("Update.java")).findFirst().orElseThrow();
        assertThat(update.nodesOf(MethodCallExpr.class).stream().filter(Repositories::isRepositoryCall)
                .map(MethodCallExpr::getNameAsString)).containsExactlyInAnyOrder("findById", "save");
        assertThat(update.nodesOf(MethodReferenceExpr.class)).allMatch(Repositories::isRepositoryReference);
        assertThat(new LostUpdateRule().checkProject(project)).hasSize(1);
    }

    @Test
    public void rejectsUnrelatedNamesAndShadowing() {
        for (String declarations : List.of(
                "interface JpaRepository<T, ID> {} interface Ledger extends JpaRepository<Invoice, Long> {}",
                "import business.JpaRepository; interface Ledger extends JpaRepository<Invoice, Long> {}",
                "interface Ledger extends business.JpaRepository<Invoice, Long> {}",
                "interface Ledger { Invoice save(Invoice row); }")) {
            SourceFile file = RuleTests.project(Map.of("Test.java", declarations
                    + " class Handler { public void run(Ledger book, Invoice row) { book.save(row); } }")).getFirst();
            assertThat(file.nodesOf(MethodCallExpr.class)).as(declarations).noneMatch(Repositories::isRepositoryCall);
        }
    }

    @Test
    public void bindsEntityAtTheSpringDataParentInsteadOfGuessingFromFirstTypeArgument() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "Invoice.java", "@Entity class Invoice {}",
                "Options.java", "class Options {}",
                "Ledger.java", """
                        interface Settings<T> {}
                        interface Base<ID, T> extends CrudRepository<T, ID> {}
                        interface Ledger extends Settings<Options>, Base<Long, Invoice> {}
                        class Billing {
                            public void run(Ledger amounts, Invoice row) { amounts.save(row); }
                        }
                        """));
        ProjectClasses classes = ProjectClasses.of(files);
        assertThat(RepositoryEntities.entityOf(classes.find("Ledger").orElseThrow(), classes))
                .containsSame(classes.find("Invoice").orElseThrow());
    }
}
