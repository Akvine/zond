package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.MapperMissesFieldRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class MapperPropertiesPrecisionTest {
    @Test
    public void generatedColumnsAndBooleanSettersAreRecognized() {
        String source = """
                import java.util.Date;
                @Data class Input { Long id; String code; Date created; boolean isTeam; }
                @Entity @Data class Row {
                    @Id @GeneratedValue Long id;
                    String code;
                    Date created = new Date();
                    boolean isTeam;
                }
                class Mapper {
                    public Row map(Input input) {
                        Row row = new Row();
                        row.setCode(input.getCode());
                        row.setTeam(input.isTeam());
                        return row;
                    }
                }
                """;
        assertThat(warnings(source)).isEmpty();
        assertThat(warnings(source.replace("@GeneratedValue", ""))).singleElement().asString().contains("'id'");
        assertThat(warnings(source.replace(" = new Date()", ""))).singleElement().asString().contains("'created'");
        assertThat(warnings(source.replace("boolean isTeam", "Boolean isTeam"))).singleElement().asString()
                .contains("'isTeam'");
    }

    @Test
    public void aNestedEntityAndARealSourceAreDifferent() {
        String source = """
                class Owner { Long id; }
                @Data class Order { Long id; String name; Owner owner; }
                class Mapper {
                    public Order build(Owner owner) {
                        Order order = new Order();
                        order.setOwner(owner);
                        order.setName("A");
                        return order;
                    }
                }
                """;
        assertThat(warnings(source)).isEmpty();
        assertThat(warnings(source.replace("build(Owner owner)", "build(Owner owner, Order old)")))
                .singleElement().asString().contains("'id'");
    }

    private List<String> warnings(String source) {
        return RuleTests.checkProject(new MapperMissesFieldRule(), Map.of("Mapper.java", source)).stream()
                .map(Violation::message).toList();
    }
}
