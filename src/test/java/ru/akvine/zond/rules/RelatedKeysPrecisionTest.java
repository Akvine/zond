package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.CheckThenInsertWithoutUniqueRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class RelatedKeysPrecisionTest {
    private static final String SCHEMA = """
            create table partners (id bigint primary key, code varchar(40) not null unique);
            create table contracts (id bigint primary key, partner_id bigint, partner_ref varchar(40) not null);
            create unique index uq_contract on contracts(partner_ref);
            """;
    private static final String SERVICE = """
            @Service class ContractService {
                private ContractRepository repository;
                public void create(Partner other) {
                    Partner selected = loadPartner();
                    Long id = selected.getId();
                    Optional<Contract> contract = repository.findByPartnerId(id);
                    if (contract.isPresent()) { return; }
                    Contract created = new Contract().setPartnerRef(selected.getCode()).setPartner(selected);
                    repository.save(created);
                }
            }
            """;

    @Test
    public void verifiesBothEndsOfTheUniqueKey(@TempDir Path directory) {
        assertThat(scan(directory.resolve("valid"), SCHEMA, SERVICE)).isEmpty();
        assertThat(scan(directory.resolve("other"), SCHEMA, SERVICE.replace("selected.getCode()", "other.getCode()")))
                .hasSize(1);
        assertThat(scan(directory.resolve("changed"), SCHEMA, SERVICE.replace("repository.save(created);",
                "created.setPartnerRef(null); repository.save(created);"))).hasSize(1);
        assertThat(scan(directory.resolve("unprotected"), SCHEMA.replace("unique index", "index"), SERVICE)).hasSize(1);
        String replaced = SCHEMA + "drop index uq_contract; create index uq_contract on contracts(partner_ref);";
        assertThat(scan(directory.resolve("replaced"), replaced, SERVICE)).hasSize(1);
        assertThat(scan(directory.resolve("twice"), SCHEMA, SERVICE.replace(".setPartner(selected)",
                ".setPartnerRef(other.getCode()).setPartner(selected)"))).hasSize(1);
        List<Violation> nullable = scan(directory.resolve("optional"), SCHEMA.replace("not null", ""), SERVICE);
        assertThat(nullable).singleElement().satisfies(issue -> {
            assertThat(issue.message()).containsIgnoringCase("partner_ref").contains("NULL");
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
    }

    private List<Violation> scan(Path directory, String ddl, String service) {
        return new ProjectFixture(directory)
                .source("Partner.java", """
                        @Entity @Data @Table(name = "partners")
                        class Partner { @Id private Long id; private String code; }
                        """)
                .source("Contract.java", """
                        @Entity @Data @Accessors(chain = true) @Table(name = "contracts")
                        class Contract {
                            @Id private Long id;
                            @JoinColumn(name = "partner_id") @OneToOne private Partner partner;
                            @Column(name = "partner_ref") private String partnerRef;
                        }
                        """)
                .source("ContractRepository.java", """
                        interface ContractRepository extends JpaRepository<Contract, Long> {
                            Optional<Contract> findByPartnerId(Long id);
                        }
                        """)
                .source("ContractService.java", service)
                .write("db/migration/V1__init.sql", ddl)
                .check(new CheckThenInsertWithoutUniqueRule());
    }


    @Test
    public void missingDdlDoesNotDisproveOneToOneEnforcement(@TempDir Path directory) {
        assertThat(scan(directory.resolve("missing"), "create table other_table(id bigint);", SERVICE))
                .singleElement().satisfies(issue -> {
                    assertThat(issue.message()).contains("@OneToOne", "partner_id").contains("схем");
                    assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
                });
        String withoutUnique = SCHEMA.replace("unique index", "index");
        assertThat(scan(directory.resolve("known"), withoutUnique, SERVICE)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("миграциях").contains("partner_id");
            assertThat(issue.confidence()).isEqualTo(Confidence.PROBABLE);
        });
    }
}
