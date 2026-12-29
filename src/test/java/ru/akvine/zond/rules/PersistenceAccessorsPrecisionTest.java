package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.logical.ClosedHibernateSessionRule;
import ru.akvine.zond.rules.logical.EntityManagerClearBeforeFlushRule;
import ru.akvine.zond.rules.logical.EntityRefreshLosesChangesRule;
import ru.akvine.zond.rules.logical.InvalidEntityStateRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class PersistenceAccessorsPrecisionTest {
    private static final String SOURCE = """
            class Order {
                String note;
                @Transient String memo;
                @OneToMany List<Child> children;
                public void update(String s) { this.note = s; }
                public void setNote(String s) { this.memo = s; }
                public void rename(String s) { note = s; }
                public void setSkipped(String s) { }
                public void setTitle(String s) { this.note = s; }
                public List<Child> getChildren() { return children; }
            }
            class Box {
                Order field;
                public Order read() { return this.field; }
                public Order getField() { return field; }
                public void write(Order o) { this.field = o; }
                public void setField(Order value) { field = value; }
                public Box keep(Order value) { this.field = value; return this; }
                public Box duplicate() { Box b = new Box(); b.setField(getField()); return b; }
                public Box copyDirect() { Box b = new Box(); b.field = field; return b; }
                public Order pass(Order field) { return field; }
                public Order forwarded() { return read(); }
                public Box identity() { return this; }
                public void erase() { field = null; }
                public void assign(Order o) { write(o); }
            }
            class Client {
                public void run(EntityManager em) {
                    Order order = em.find(Order.class, 1);
                    Order other = em.find(Order.class, 2);
                    Box first = new Box();
                    Box second = new Box();
                    Box alias = first;
                    %s
                }
            }
            """;

    public static void verify(EnterpriseRule rule, String body, int expected) {
        ScanContext context = EnterpriseSamples.sample(SOURCE.formatted(body));
        AnalysisRun run = new AnalysisRun(context.sources(), new MethodStore(Path.of("."), null, 64), 64, false);
        assertThat(rule.checkContext(context)).as(body).hasSize(expected);
        assertThat(run.partial()).as(run.coverage().summary().toString()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "first.write(order); em.refresh(first.read());",
            "first.write(order); em.refresh(first.field);",
            "first.field = order; em.refresh(first.read());",
            "first.field = order; em.refresh(alias.field);",
            "alias.write(order); em.refresh(first.field);",
            "first.write(order); second.write(other); em.refresh(first.read());",
            "first.write(other); alias.field = order; em.refresh(first.read());",
            "first.field = other; alias.write(order); em.refresh(first.field);",
            "first.setField(order); em.refresh(alias.getField());",
            "first.assign(order); em.refresh(alias.forwarded());",
            "em.refresh(first.keep(order).read());",
            "em.refresh(first.keep(order).field);",
            "first.write(order); em.refresh(first.identity().read());",
            "first.write(order); em.refresh(first.duplicate().read());",
            "first.write(order); em.refresh(first.copyDirect().read());",
            "first.field = order; em.refresh(first.duplicate().field);",
            "first.write(order); Box copy = first.duplicate(); first.erase(); em.refresh(copy.read());",
            "first.write(order); em.refresh(second.pass(first.read()));",
            "first.write(other); first = second; first.write(order); em.refresh(first.read());",
            "first.write(order); alias = second; alias.write(other); em.refresh(first.read());",
            "first.field = order; first = second; first.field = other; em.refresh(alias.field);",
            "first.write(order); Box copy = first.copyDirect(); first.write(other); em.refresh(copy.field);"
    })
    public void directAndIndirectAccessReferToOneObject(String operation) {
        verify(new InvalidEntityStateRule(), "em.detach(order); " + operation, 1);
        verify(new InvalidEntityStateRule(), "em.detach(other); " + operation, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "first.field = order; first.read().getChildren().size();",
            "first.write(order); first.field.getChildren().size();",
            "first.keep(order).getField().getChildren().size();",
            "first.write(order); first.duplicate().read().getChildren().size();"
    })
    public void preservesLazyAssociationAcrossAccessors(String operation) {
        verify(new ClosedHibernateSessionRule(), "em.detach(order); " + operation, 1);
        verify(new ClosedHibernateSessionRule(), "em.detach(other); " + operation, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "first.field = order; em.refresh(first.read());",
            "first.write(order); em.refresh(first.field);",
            "first.write(order); em.refresh(first.keep(order).field);",
            "em.refresh(first.keep(order).getField());"
    })
    public void refreshAfterAWriteUsesTheManagedInstance(String operation) {
        verify(new EntityRefreshLosesChangesRule(), "order.setTitle(\"a\"); " + operation, 1);
        verify(new EntityRefreshLosesChangesRule(), "order.setTitle(\"a\"); em.flush(); " + operation, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"update", "rename", "setTitle"})
    public void tracksTheActualFieldEvenAcrossEmptyStatements(String method) {
        String mutation = "; order." + method + "(\"new\");";
        verify(new EntityRefreshLosesChangesRule(), mutation + "em.refresh(order);", 1);
        verify(new EntityRefreshLosesChangesRule(), mutation + "em.flush(); em.refresh(order);", 0);
        verify(new EntityManagerClearBeforeFlushRule(), mutation + "em.clear();", 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"setNote", "setSkipped"})
    public void writingATransientFieldOrNothingDoesNotInvalidateStoredData(String method) {
        verify(new EntityRefreshLosesChangesRule(), "order." + method + "(\"new\"); em.refresh(order);", 0);
        verify(new EntityManagerClearBeforeFlushRule(), "order." + method + "(\"new\"); em.clear();", 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"first.write(order);", "first.read();", "first.getField();", "first.keep(order);",
            "first = first.duplicate();", "first = first.copyDirect();", "first.pass(other);"})
    public void pureAccessorsDoNotConsumeTheBudgetForPersistence(String statement) {
        String operation = "first.field = order; " + statement.repeat(80) + "em.refresh(first.read());";
        verify(new InvalidEntityStateRule(), "em.detach(order); " + operation, 1);
        verify(new InvalidEntityStateRule(), "em.detach(other); " + operation, 0);
    }

    @Test
    public void nullOverwriteRemovesPreviousValue() {
        verify(new InvalidEntityStateRule(), "first.write(new Order()); alias.erase(); em.refresh(first.field);", 0);
        verify(new InvalidEntityStateRule(), "first.field = new Order(); alias.write(null); em.refresh(first.read());", 0);
    }
}
