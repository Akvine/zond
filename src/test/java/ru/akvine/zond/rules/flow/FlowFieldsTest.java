package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.printer.DefaultPrettyPrinter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class FlowFieldsTest {
    public static final class ScopePrinter extends DefaultPrettyPrinter {
        private final Node scope;
        private int prints;

        public ScopePrinter(Node scope) {
            this.scope = scope;
        }

        @Override
        public String print(Node node) {
            if (node == scope) {
                prints++;
            }
            return super.print(node);
        }
    }

    @Test
    public void computesLiteralCollectionOnceAcrossMethodsAndSummaryPasses() {
        CompilationUnit unit = StaticJavaParser.parse("""
                class Menu {
                    final List<String> choices = List.of("start", "stop");
                    int first() { return 1; }
                    int second() { return 2; }
                }
                """);
        Node scope = unit.findFirst(MethodCallExpr.class).orElseThrow().getScope().orElseThrow();
        ScopePrinter printer = new ScopePrinter(scope);
        unit.printer(printer);
        FlowAnalysis analysis = FlowAnalysis.of(List.of());
        List<MethodDeclaration> methods = unit.findAll(MethodDeclaration.class);
        for (int pass = 0; pass < 10; pass++) {
            for (int index = 0; index < methods.size(); index++) {
                FlowInterpreter interpreter = new FlowInterpreter(analysis, pass % 2 == 0);
                FlowSummary summary = interpreter.run(methods.get(index), Map.of());
                assertThat(summary.returned().isConstant(index + 1)).isTrue();
            }
        }
        assertThat(printer.prints).isOne();
        FlowAnalysis.of(List.of()).initialFields(unit.getType(0));
        assertThat(printer.prints).isEqualTo(2);
    }

    @Test
    public void constructorsAndMethodsUseDifferentValuesForAnInstanceBeingConstructed() {
        CompilationUnit unit = StaticJavaParser.parse("""
                class Registry {
                    static final Registry INSTANCE = new Registry();
                    static final Object LOCK = new Object();
                    volatile Object current;
                    @Nullable String value;
                    @NonNull Object other;
                    int low, high;
                }
                """);
        FlowFields fields = FlowAnalysis.of(List.of()).initialFields(unit.getType(0));
        assertThat(fields.names()).containsExactlyInAnyOrder(
                "this.INSTANCE", "this.LOCK", "this.value", "this.other", "this.low", "this.high");
        assertThatThrownBy(() -> fields.names().clear()).isInstanceOf(UnsupportedOperationException.class);
        Map<String, String> declared = new HashMap<>();
        Map<String, String> primitives = new HashMap<>();
        FlowState method = new FlowState();
        FlowState constructor = new FlowState();
        FlowValue parameter = FlowValue.parameter(0);
        method.assign("value", parameter);
        fields.initialize(method, false, declared, primitives);
        fields.initialize(constructor, true, new HashMap<>(), new HashMap<>());
        assertThat(method.get("value")).isSameAs(parameter);
        assertThat(method.get("this.value").nullness()).isEqualTo(FlowValue.Nullness.MAYBE_NULL);
        assertThat(method.get("this.other").isNotNull()).isTrue();
        assertThat(declared).containsEntry("this.value", "String");
        assertThat(primitives).isEqualTo(Map.of("this.low", "int", "this.high", "int"));
        assertThat(constructor.get("this.LOCK").isNotNull()).isTrue();
        assertThat(constructor.get("this.INSTANCE")).isSameAs(FlowValue.unknown());
        constructor.assign("this.INSTANCE", FlowValue.notNull("assigned", null));
        fields.restore(constructor, true);
        assertThat(constructor.get("this.INSTANCE")).isSameAs(FlowValue.unknown());
        assertThat(method.get("this.INSTANCE").isNotNull()).isTrue();
    }

    @Test
    public void aSharedLiteralDoesNotShareMutableReferencesOrState() {
        CompilationUnit unit = StaticJavaParser.parse("""
                class Menu {
                    final List<String> choices = List.of("start", "stop");
                    List<String> changing = List.of("on");
                }
                """);
        FlowFields fields = FlowAnalysis.of(List.of()).initialFields(unit.getType(0));
        FlowState left = new FlowState();
        FlowState right = new FlowState();
        fields.initialize(left, false, new HashMap<>(), new HashMap<>());
        fields.initialize(right, false, new HashMap<>(), new HashMap<>());
        Sequence original = right.heap.sequence("this.choices");
        assertThat(original.values()).extracting(SequenceOps::text).containsExactly("start", "stop");
        assertThat(left.heap.sequence("this.changing")).isNull();
        left.heap.alias("old", "this.choices");
        left.heap.replaceSequence("this.choices", new Sequence(Sequence.Kind.LIST, List.of()));
        assertThat(left.heap.sequence("old").values()).isEmpty();
        assertThat(right.heap.sequence("this.choices")).isSameAs(original);
        fields.restore(left, false);
        assertThat(left.heap.sequence("this.choices")).isSameAs(original);
        assertThat(left.heap.aliases("this.choices", true)).doesNotContain("old");
        assertThat(left.heap.sequence("old").values()).isEmpty();
    }

    @Test
    public void equivalentTypesInDifferentTreesKeepTheirOwnDiagnosticOrigins() {
        ClassOrInterfaceDeclaration first = StaticJavaParser.parse("class Data { @Nullable String value; }")
                .getClassByName("Data").orElseThrow();
        ClassOrInterfaceDeclaration second = first.clone();
        FlowAnalysis analysis = FlowAnalysis.of(List.of());
        FlowFields fields = analysis.initialFields(first);
        assertThat(analysis.initialFields(first)).isSameAs(fields);
        FlowState state = new FlowState();
        analysis.initialFields(second).initialize(state, false, new HashMap<>(), new HashMap<>());
        assertThat(state.get("this.value").origin()).isSameAs(second.getFields().getFirst().getVariable(0));
    }

    @Test
    public void assignmentsStillInvalidateCorrelationsAndObservationsIndependently() {
        FlowState state = new FlowState();
        FlowValue present = FlowValue.notNull("checked", null);
        state.assign("result", FlowValue.unknown());
        state.correlate(new FlowState.Correlation("result", "flag", true, present, Set.of("flag")));
        state.assign("flag", FlowValue.bool());
        state.applyCondition("flag", true);
        assertThat(state.get("result")).isSameAs(FlowValue.unknown());

        state.implyByCondition("value.ready()", true, "result", present);
        state.assign("this.value", FlowValue.unknown());
        state.learn("value.ready()", FlowValue.number(1, 1), Set.of("value"));
        assertThat(state.get("result")).isSameAs(FlowValue.unknown());
        state.learn("this.value.get()", present, Set.of("value"));
        state.learn("other.get()", present, Set.of("other"));
        state.assign("this.value", FlowValue.unknown());
        assertThat(state.fact("value.ready()")).isNull();
        assertThat(state.fact("this.value.get()")).isNull();
        assertThat(state.fact("other.get()")).isSameAs(present);
    }

    @Test
    public void getterLookupRequiresAnUnambiguousStableInstanceField() {
        CompilationUnit unit = StaticJavaParser.parse("""
                class Data {
                    String ignored, value;
                    volatile String current;
                    static String shared;
                    String getValue(int index) { return ignored; }
                    String getValue() { return this.value; }
                    String getCurrent() { return current; }
                    String getShared() { return shared; }
                    void run(Data data) {
                        data.getValue();
                        data.getCurrent();
                        data.getShared();
                    }
                }
                """);
        FlowState state = new FlowState();
        state.assign("data", FlowValue.parameter(0));
        List<MethodCallExpr> calls = unit.findAll(MethodCallExpr.class);
        assertThat(FlowInterpreter.heapName(calls.get(0), state)).isEqualTo("data.value");
        assertThat(FlowInterpreter.heapName(calls.get(1), state)).isNull();
        assertThat(FlowInterpreter.heapName(calls.get(2), state)).isNull();
    }
}
