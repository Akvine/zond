package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.printer.DefaultPrettyPrinter;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class FlowExpressionTextTest {
    public static final class CountingPrinter extends DefaultPrettyPrinter {
        private int prints;

        @Override
        public String print(Node node) {
            prints++;
            return super.print(node);
        }
    }

    @Test
    public void printsOncePerNodeAndNeverSharesBetweenInterpreters() {
        CountingPrinter printer = new CountingPrinter();
        List<MethodCallExpr> calls = calls("value.read(); value.read();", printer);
        FlowExpressionText text = new FlowExpressionText();
        assertThat(text.render(calls.getFirst())).isEqualTo("value.read()");
        assertThat(text.render(calls.getFirst())).isEqualTo("value.read()");
        assertThat(printer.prints).isOne();

        assertThat(text.render(calls.getLast())).isEqualTo("value.read()");
        assertThat(printer.prints).isEqualTo(2);
        assertThat(new FlowExpressionText().render(calls.getFirst())).isEqualTo("value.read()");
        assertThat(printer.prints).isEqualTo(3);
    }

    @Test
    public void avoidsFormattingMethodChainsForStaticLibraryLookups() {
        CountingPrinter printer = new CountingPrinter();
        List<MethodCallExpr> calls = calls("java.lang.Math.abs(i); service.get().abs(i);", printer);
        FlowExpressionText text = new FlowExpressionText();
        Expression qualifiedName = calls.getFirst().getScope().orElseThrow();
        assertThat(text.typeName(qualifiedName)).isEqualTo("java.lang.Math");
        assertThat(text.typeName(qualifiedName)).isEqualTo("java.lang.Math");
        MethodCallExpr get = calls.stream().filter(call -> call.getNameAsString().equals("get")).findFirst().orElseThrow();
        assertThat(text.typeName(get)).isEmpty();
        assertThat(printer.prints).isOne();
    }

    @Test
    public void enforcesEntryAndCharacterBudgetsWithoutTruncatingText() {
        CountingPrinter printer = new CountingPrinter();
        FlowExpressionText text = new FlowExpressionText();
        String longName = "a".repeat(FlowExpressionText.MAX_CHARACTERS);
        MethodCallExpr huge = calls(longName + "();", printer).getFirst();
        assertThat(text.render(huge)).isEqualTo(longName + "()");
        assertThat(text.render(huge)).isEqualTo(longName + "()");
        assertThat(printer.prints).isEqualTo(2);

        List<MethodCallExpr> items = calls("get();".repeat(FlowExpressionText.MAX_ENTRIES + 1), printer);
        items.forEach(text::render);
        int before = printer.prints;
        assertThat(text.render(items.getFirst())).isEqualTo("get()");
        assertThat(printer.prints).isEqualTo(before);
        assertThat(text.render(items.getLast())).isEqualTo("get()");
        assertThat(printer.prints).isEqualTo(before + 1);
    }

    @Test
    public void onlyPrintsWhenAStoredFactOrCorrelationCanChangeTheValue() {
        CountingPrinter printer = new CountingPrinter();
        MethodCallExpr check = calls("value.read();", printer).getFirst();
        FlowState state = new FlowState();
        FlowInterpreter interpreter = new FlowInterpreter(call -> Optional.empty(), true);
        FlowValue unknown = FlowValue.unknown();
        assertThat(interpreter.known(check, unknown, state)).isSameAs(unknown);
        interpreter.refineBranch(state, check, true);
        assertThat(printer.prints).isZero();

        FlowValue known = FlowValue.number(1, 1);
        state.learn("value.read()", known, Set.of("value"));
        FlowValue notNull = FlowValue.notNull("created", check);
        assertThat(interpreter.known(check, notNull, state)).isSameAs(notNull);
        assertThat(printer.prints).isZero();
        assertThat(interpreter.known(check, FlowValue.anyNumber(), state)).isSameAs(known);

        state.assign("result", unknown);
        state.correlate(new FlowState.Correlation("result", "value.read()", true, known, Set.of("value")));
        interpreter.refineBranch(state, check, true);
        assertThat(state.get("result")).isSameAs(known);
        assertThat(printer.prints).isOne();

        state.assign("value", unknown);
        assertThat(state.hasFacts()).isFalse();
        assertThat(state.hasCorrelations()).isFalse();
        assertThat(interpreter.known(check, unknown, state)).isSameAs(unknown);
    }

    public List<MethodCallExpr> calls(String body, CountingPrinter printer) {
        CompilationUnit unit = StaticJavaParser.parse("class Example { public void run() { " + body + " } }");
        unit.printer(printer);
        return unit.findAll(MethodCallExpr.class);
    }
}
