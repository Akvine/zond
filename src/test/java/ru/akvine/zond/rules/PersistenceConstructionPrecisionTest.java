package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.ClosedHibernateSessionRule;
import ru.akvine.zond.rules.logical.EntityRefreshLosesChangesRule;
import ru.akvine.zond.rules.logical.InvalidEntityStateRule;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class PersistenceConstructionPrecisionTest {
    private static final String SOURCE = """
            import java.util.*;
            import lombok.*;
            import lombok.experimental.Accessors;
            class Order {
                String note;
                @OneToMany List<Child> children;
                public String getNote() { return note; }
                public void rename(String s) { note = s; }
            }
            %s
            class Client {
                public void run(EntityManager em) {
                    Order order = em.find(Order.class, 1);
                    Order other = em.find(Order.class, 2);
                    %s
                }
            }
            """;

    public static Stream<Arguments> constructed() {
        return Stream.of(
                Arguments.of("class Box { Order field; public Box(Order order) { this.field = order; } }",
                        "em.refresh(new Box(order).field);"),
                Arguments.of("class Box { Order field; public Box(Order o) { field = o; } }",
                        "em.refresh(new Box(order).field);"),
                Arguments.of("class Box { Order field; public Box(Order o) { field = o; } public Order read(){return field;} }",
                        "em.refresh(new Box(order).read());"),
                Arguments.of("class Box { Order field; public Box(Order field) { this.field = field; } }",
                        "em.refresh(new Box(order).field);"),
                Arguments.of("class Box { Order field; public Box(Order o, Order b) { this.field = b; } }",
                        "em.refresh(new Box(other,order).field);"),
                Arguments.of("class Box { Order field; public Box(Order o) { this.field = Objects.requireNonNull(o); } }",
                        "em.refresh(new Box(order).field);"),
                Arguments.of("class Box { Order field; public Box(Order o) { field = null; field = o; } }",
                        "em.refresh(new Box(order).field);"),
                Arguments.of("class Box { Order field; public Box(Order o) { setOrder(o); } public void setOrder(Order o) { field = o; } }",
                        "em.refresh(new Box(order).field);"),
                Arguments.of("class Box { Order field; public Box(Order o) { this(o,0); } public Box(Order o,int n) { field = o; } }",
                        "em.refresh(new Box(order).field);"),
                Arguments.of("class Box { Order field; public Box(Order x) { this.field = x; } public Box(int num) { this.field = null; } }",
                        "em.refresh(new Box(order).field);"));
    }

    public static Stream<Arguments> generated() {
        return Stream.of(
                Arguments.of("@Data class Box { Order row; }",
                        "Box b=new Box(); b.setRow(order); em.refresh(b.getRow());"),
                Arguments.of("@Data class Box { Order row; }",
                        "Box b=new Box(); b.setRow(order); em.refresh(b.row);"),
                Arguments.of("@Data class Box { Order row; }",
                        "Box b=new Box(); b.row=order; em.refresh(b.getRow());"),
                Arguments.of("@Getter @Setter class Box { Order row; }",
                        "Box b=new Box(); b.setRow(order); em.refresh(b.getRow());"),
                Arguments.of(" class Box { @Getter @Setter Order row; }",
                        "Box b=new Box(); b.setRow(order); em.refresh(b.getRow());"),
                Arguments.of("@Getter @AllArgsConstructor class Box { Order row; }",
                        "em.refresh(new Box(order).getRow());"),
                Arguments.of("@Value class Box { Order row; }",
                        "em.refresh(new Box(order).getRow());"),
                Arguments.of("@Data class Box { final Order row; }",
                        "em.refresh(new Box(order).getRow());"),
                Arguments.of("@Getter @RequiredArgsConstructor class Box { final Order row; int count; }",
                        "em.refresh(new Box(order).getRow());"),
                Arguments.of("@Getter @RequiredArgsConstructor class Box { @NonNull Order row; int count; }",
                        "em.refresh(new Box(order).getRow());"),
                Arguments.of("@Data @Accessors(chain=true) class Box { Order row; }",
                        "em.refresh(new Box().setRow(order).getRow());"),
                Arguments.of("@Data @Accessors(fluent=true) class Box { Order row; }",
                        "em.refresh(new Box().row(order).row());"),
                Arguments.of("@Data @Accessors(prefix=\"m\") class Box { Order mRow; }",
                        "Box b=new Box(); b.setRow(order); em.refresh(b.getRow());"),
                Arguments.of("@Data class Box { Order row; }",
                        "Box b=new Box(); Box a=b; b.setRow(other); a.setRow(order); em.refresh(b.getRow());"),
                Arguments.of("@Data class Box { Order row; }",
                        "Box b=new Box(); Box a=new Box(); b.setRow(order); a.setRow(other); em.refresh(b.getRow());"),
                Arguments.of("@Data class Box { Order row; Order override; public Order getRow(){return override;} }",
                        "Box b=new Box(); b.setRow(other); b.override=order; em.refresh(b.getRow());"),
                Arguments.of("@Data class Box { Order row; Order other; public void setRow(Order input){this.other=input;} }",
                        "Box b=new Box(); b.row=order; b.setRow(other); em.refresh(b.getRow());"));
    }

    public static Stream<Arguments> records() {
        return Stream.of(
                Arguments.of("record Box(Order row) {  }",
                        "em.refresh(new Box(order).row());"),
                Arguments.of("record Box(Order row) {  }",
                        "Box b=new Box(order); em.refresh(b.row());"),
                Arguments.of("record Box(Order row, Order backup) {  }",
                        "Box b=new Box(other,order); em.refresh(b.backup());"),
                Arguments.of("record Box(Order row, Order backup) { public Order row() { return backup; } }",
                        "Box b=new Box(other,order); em.refresh(b.row());"),
                Arguments.of("record Box(Order row) { public Box { Objects.requireNonNull(row); } }",
                        "em.refresh(new Box(order).row());"),
                Arguments.of("record Box(Order row) { public Box(Order row) { this.row = row; } }",
                        "em.refresh(new Box(order).row());"),
                Arguments.of("record Box(Order row) { public Box { row = Objects.requireNonNull(row); } }",
                        "em.refresh(new Box(order).row());"),
                Arguments.of("record Box(Order row) {  }",
                        "Box b=new Box(order); Box copy=new Box(b.row()); em.refresh(copy.row());"),
                Arguments.of("record Box(Order row) {} record Wrapper(Box box) {}",
                        "em.refresh(new Wrapper(new Box(order)).box().row());"));
    }

    public static Stream<Arguments> lazy() {
        return Stream.of(
                Arguments.of("record Box(Order row) {}",
                        "new Box(order).row().getChildren().size();"),
                Arguments.of("@Data class Box { Order row; }",
                        "Box b=new Box(); b.setRow(order); b.getRow().getChildren().size();"));
    }

    public static Stream<Arguments> pending() {
        return Stream.of(
                Arguments.of("record Box(Order row) {}",
                        "new Box(order).row().rename(\"new\"); em.refresh(order);"),
                Arguments.of("class Box { Order row; public Box(Order value){row=value;} }",
                        "new Box(order).row.rename(\"new\"); em.refresh(order);"));
    }

    @ParameterizedTest
    @MethodSource({"constructed", "generated", "records"})
    public void preservesWhichArgumentFlowsToTheRead(String type, String body) {
        EnterpriseSamples.verify(new InvalidEntityStateRule(),
                SOURCE.formatted(type, "em.detach(order); " + body),
                SOURCE.formatted(type, "em.detach(other); " + body));
    }

    @ParameterizedTest
    @MethodSource("lazy")
    public void aNestedEntityMayOutliveItsSession(String type, String body) {
        EnterpriseSamples.verify(new ClosedHibernateSessionRule(),
                SOURCE.formatted(type, "em.detach(order); " + body),
                SOURCE.formatted(type, "em.detach(other); " + body));
    }

    @ParameterizedTest
    @MethodSource("pending")
    public void changesToTheEmbeddedEntityAreVisibleToRefresh(String type, String body) {
        EnterpriseSamples.verify(new EntityRefreshLosesChangesRule(), SOURCE.formatted(type, body),
                SOURCE.formatted(type, body.replace("em.refresh(order);", "em.flush(); em.refresh(order);")));
    }

    @Test
    public void evaluatesArgumentsBeforeBindingAnInstance() {
        String holder = "class Box { Order row; public Box(Order x) { this.row = x; } public Order row() { return row; } }";
        String call = "Box b = new Box(em.merge(other)); %s em.refresh(b.row());";
        EnterpriseSamples.verify(new InvalidEntityStateRule(),
                SOURCE.formatted(holder, call.formatted("em.detach(b.row());")),
                SOURCE.formatted(holder, call.formatted("em.detach(order);")));
        EnterpriseSamples.verify(new InvalidEntityStateRule(),
                SOURCE.formatted(holder, call.formatted("em.detach(other);")),
                SOURCE.formatted(holder, call.formatted("em.detach(order);")));
        String proxy = "Box b = new Box(em.getReference(Order.class, 3)); %s b.row.getNote();";
        EnterpriseSamples.verify(new ClosedHibernateSessionRule(),
                SOURCE.formatted(holder, proxy.formatted("em.detach(b.row);")),
                SOURCE.formatted(holder, proxy.formatted("em.detach(other);")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "class Box { Order row; public Box(Order value){ row = value; row = null; } }",
            "class Box { Order row; public Box(Order value){ Order row = value; } }",
            "class Box { Order row; public Box(Order value){ if (flag) { row = value; } } }",
            "class Box { Order row; public Box(Order value){ row = factory(value); } }",
            "class Box { Order row; public Box(Order value){ row = value; reset(); } }"
    })
    public void doesNotAssumeAnUnprovenConstructorMapping(String type) {
        String code = SOURCE.formatted(type, "em.detach(order); Box b = new Box(order); em.refresh(b.row);");
        assertThat(new InvalidEntityStateRule().checkContext(EnterpriseSamples.sample(code))).isEmpty();
    }

    @Test
    public void compactConstructorCanReplaceTheComponent() {
        String type = "record Box(Order row, Order backup) { public Box { row = backup; } }";
        String call = "em.refresh(new Box(other, order).row());";
        EnterpriseSamples.verify(new InvalidEntityStateRule(),
                SOURCE.formatted(type, "em.detach(order); " + call),
                SOURCE.formatted(type, "em.detach(other); " + call));
    }
}
