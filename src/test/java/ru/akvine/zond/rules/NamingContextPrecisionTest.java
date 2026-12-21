package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.NamingConventionRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class NamingContextPrecisionTest {
    private final NamingConventionRule rule = new NamingConventionRule();

    @Test
    public void nestedPropertySeparatorRequiresASpringDataContract() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "BaseStore.java", "interface BaseStore<T> extends JpaRepository<T, Long> {}",
                "Orders.java", """
                        interface Orders extends BaseStore<Order> {
                            @Query("from Order o where o.seller.code = :code")
                            List<Order> findBySeller_Code(String code);
                            boolean existsBySeller_Address_City(String city);
                            List<Order> findBySeller_invalid(String name);
                            void load_all();
                            default void findByCompany_Id() {}
                        }
                        """,
                "Index.java", "interface Index { void findByCompany_Id(); }"));
        assertThat(files.stream().flatMap(source -> rule.check(source).stream()))
                .extracting(Violation::message).hasSize(4)
                .allMatch(text -> text.contains("findBySeller_invalid") || text.contains("load_all")
                        || text.contains("findByCompany_Id"));
    }

    @Test
    public void lowercasePackagesAndNamedLocalConstantsAreValid() {
        assertThat(RuleTests.lines(rule, """
                package org.sample._shared;
                class Formatter {
                    public void print(String input) {
                        final String PLACEHOLDER = "?";
                        final String FROM_USER = input;
                        int LIMIT = 18;
                    }
                }
                """)).containsExactly(5, 6);
        assertThat(RuleTests.lines(rule, "package org._Shared; class Formatter {}")).containsExactly(1);
    }
}
