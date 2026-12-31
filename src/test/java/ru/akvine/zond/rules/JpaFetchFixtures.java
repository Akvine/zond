package ru.akvine.zond.rules;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public final class JpaFetchFixtures {
    public static final String IMPORTS = """
            import java.util.*;
            import jakarta.persistence.*;
            import jakarta.persistence.criteria.*;
            import org.springframework.data.domain.*;
            import org.springframework.data.jpa.domain.Specification;
            import org.springframework.data.jpa.repository.JpaRepository;
            import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
            import org.springframework.data.jpa.repository.Query;
            import org.springframework.data.jpa.repository.EntityGraph;
            """;
    public static final String ENTITIES = """
            @MappedSuperclass
            class Base {
                @ElementCollection List<String> info;
            }
            @Entity(name = "Entry")
            @NamedEntityGraph(name = "Entry.full", attributeNodes = @NamedAttributeNode("detail"))
            @NamedEntityGraph(name = "Entry.head", attributeNodes = @NamedAttributeNode("status"))
            class Ledger extends Base {
                @Id Long id;
                @ManyToOne Account status;
                @OneToMany List<Account> detail;
                @Transient List<Account> previews;
                @ManyToMany public Set<Account> getTeam() { return Set.of(); }
            }
            @Entity
            class Account {
                @Id Long id;
                int cost;
                @OneToMany List<Account> history;
            }
            """;
    public static final String MODEL = IMPORTS + ENTITIES;
    public static final String REPOSITORY = """
            interface LedgerRepository extends JpaRepository<Ledger,Long>, JpaSpecificationExecutor<Ledger> {
                %s
            }
            """;
    public static final String OLD = """
            dependencies {
                implementation 'org.hibernate:hibernate-core:5.6.15.Final'
                implementation 'org.springframework.data:spring-data-jpa:2.7.17'
            }
            """;
    public static final String CURRENT = """
            dependencies {
                implementation 'org.hibernate.orm:hibernate-core:6.6.11.Final'
                implementation 'org.springframework.data:spring-data-jpa:3.4.4'
            }
            """;

    private JpaFetchFixtures() {
    }

    public static String service(String repository, String action) {
        return MODEL + REPOSITORY.formatted(repository) + """
                class Reports {
                    public Object query(LedgerRepository repo, EntityManager em, int size) {
                        %s
                    }
                }
                """.formatted(action);
    }

    public static List<Violation> scan(ContextRule rule, String repository, String script) {
        String source = MODEL + REPOSITORY.formatted(repository);
        if (script.equals(OLD)) {
            source = source.replace("jakarta.persistence", "javax.persistence");
        }
        TextFile build = new TextFile(Path.of("build.gradle"), script.lines().toList(), TextFileType.GRADLE);
        ScanContext context = new ScanContext(Path.of("."), RuleTests.project(Map.of("Ledger.java", source)),
                List.of(), List.of(build));
        return rule.checkContext(context);
    }
}
