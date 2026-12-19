package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.CheckThenInsertWithoutUniqueRule;
import ru.akvine.zond.rules.performance.QueryWithoutIndexRule;
import ru.akvine.zond.rules.support.DerivedQueries;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class DerivedQueryFieldsTest {
    @TempDir
    private Path root;

    @Test
    public void directNamesWinOverRelationsAndDuplicateNamesKeepFirstField() {
        ScanContext context = new ProjectFixture(root).source("Order.java", """
                @Entity class Order {
                    @ManyToOne Tenant tenant;
                    @Column(name="first_code") Long tenantId;
                    @ManyToOne Customer customer;
                }
                """).context();
        ProjectClasses classes = ProjectClasses.of(context.sources());
        ClassOrInterfaceDeclaration order = classes.find("Order").orElseThrow();
        List<EntityMapping.MappedField> mapped = EntityMapping.fields(order, classes);
        EntityMapping.MappedField first = mapped.get(1);
        EntityMapping.MappedField duplicate = new EntityMapping.MappedField(
                first.field(), first.variable(), "later_code", first.mapping());
        List<EntityMapping.MappedField> candidates = List.of(mapped.getFirst(), first, duplicate, mapped.getLast());
        DerivedQueries.PropertyIndex fields = new DerivedQueries.PropertyIndex(candidates);
        assertThat(fields.fieldOf("tenantId")).containsSame(first);
        assertThat(fields.fieldOf("tenant")).containsSame(mapped.getFirst());
        assertThat(fields.fieldOf("customerId")).containsSame(mapped.getLast());
        assertThat(fields.fieldOf("customerIdId")).isEmpty();
        assertThat(fields.fieldOf("tenantID")).isEmpty();
        assertThat(fields.fieldOf("unknown")).isEmpty();
        assertThat(DerivedQueries.fieldOf(candidates, "tenantId")).containsSame(first);
    }

    @Test
    public void sharesOneIndexPerEntityInOneModuleAndKeepsEqualSyntaxTreesIndependent() {
        String entity = "@Entity class Account { String email; }";
        ScanContext context = new ProjectFixture(root).source("one/Account.java", entity)
                .source("two/Account.java", entity).context();
        ClassOrInterfaceDeclaration first = context.sources().getFirst().unit().getClassByName("Account").orElseThrow();
        ClassOrInterfaceDeclaration second = context.sources().getLast().unit().getClassByName("Account").orElseThrow();
        DerivedQueries.EntityFields fields = DerivedQueries.EntityFields.of(context);
        DerivedQueries.PropertyIndex index = fields.forEntity(first);
        assertThat(DerivedQueries.EntityFields.of(context).forEntity(first)).isSameAs(index);
        assertThat(fields.forEntity(second)).isNotSameAs(index);
        assertThat(fields.forEntity(second).fieldOf("email").orElseThrow().field()).isSameAs(second.getFields().getFirst());
        ScanContext module = context.forModule(context.sources(), List.of(), List.of());
        assertThat(DerivedQueries.EntityFields.of(module).forEntity(first)).isNotSameAs(index);
    }

    @Test
    public void bothRulesUseExplicitColumnAndRespectQueryOrderAndUniqueRelation() {
        ScanContext context = new ProjectFixture(root)
                .write("db/migration/V1__schema.sql", """
                        create table orders(id bigint primary key, tenant_fk bigint unique,
                                            customer_fk bigint unique, tenant_code bigint, label varchar(50));
                        """)
                .source("Order.java", """
                        @Entity @Table(name="orders") class Order {
                            @Id Long id;
                            @ManyToOne @JoinColumn(name="tenant_fk") Tenant tenant;
                            @ManyToOne @JoinColumn(name="customer_fk", unique=true) Customer customer;
                            @Column(name="tenant_code") Long tenantId;
                            String label;
                        }
                        interface OrderRepository extends JpaRepository<Order, Long> {
                            boolean existsByLabelAndTenantId(String label, Long tenantId);
                            boolean existsByCustomerId(Long customerId);
                        }
                        class Service {
                            private OrderRepository orderRepository;
                            public void save(String label, Long tenantId, Long customerId) {
                                if (orderRepository.existsByLabelAndTenantId(label, tenantId)) {
                                    return;
                                }
                                if (orderRepository.existsByCustomerId(customerId)) {
                                    return;
                                }
                                orderRepository.save(new Order());
                            }
                        }
                        """).context();
        assertThat(new QueryWithoutIndexRule().checkContext(context)).extracting(Violation::message)
                .singleElement().asString().contains("label, tenant_code").doesNotContain("tenant_fk");
        assertThat(new CheckThenInsertWithoutUniqueRule().checkContext(context)).extracting(Violation::message)
                .singleElement().asString().contains("label, tenant_code").doesNotContain("tenant_fk");
    }

    @Test
    public void onlySubsequentSavesOnTheCheckedRepositoryCount() {
        ScanContext context = new ProjectFixture(root).source("Service.java", """
                @Entity class Account { String name; }
                interface AccountRepository extends JpaRepository<Account, Long> {
                    boolean existsByName(String name);
                }
                class Service {
                    private AccountRepository leftRepository;
                    private AccountRepository rightRepository;
                    public void save(String name) {
                        leftRepository.save(new Account());
                        if (leftRepository.existsByName(name)) {
                            return;
                        }
                        if (rightRepository.existsByName(name)) {
                            return;
                        }
                        this.rightRepository.saveAndFlush(new Account());
                        rightRepository.save(new Account());
                    }
                }
                """).context();
        assertThat(new CheckThenInsertWithoutUniqueRule().checkContext(context)).extracting(Violation::message)
                .singleElement().asString().contains("rightRepository.saveAndFlush").doesNotContain("leftRepository");
    }
}
