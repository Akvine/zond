package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class FlowInterpreterSupportTest {
    @Test
    public void assignmentsIncludeUpdatesAndCallsOnTheCurrentReceiver() {
        BlockStmt body = StaticJavaParser.parseBlock("""
                {
                    x = -y;
                    this.total += ~mask;
                    ++count;
                    index--;
                    this.offset++;
                    other.value = !flag;
                    other.read();
                    this.reset();
                }
                """);
        FlowAccesses accesses = new FlowAccesses(body, Set.of("this.cache"));
        Set<String> writes = accesses.assignedIn(body);
        assertThat(writes).containsExactlyInAnyOrder("x", "this.x", "this.total", "count", "this.count",
                "index", "this.index", "this.offset", "this.cache");
        assertThat(accesses.assignedIn(body)).isSameAs(writes);
        assertThatThrownBy(() -> writes.add("bogus")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(accesses.assignedIn(body.getStatement(6))).isEmpty();
        assertThat(accesses.assignedIn(body.getStatement(7))).containsExactly("this.cache");
    }

    @Test
    public void identicalSyntaxDoesNotShareValuesAcrossDifferentExpressions() {
        ExpressionValues<NameExpr, String> values = new ExpressionValues<>();
        NameExpr first = new NameExpr("item");
        NameExpr second = first.clone();
        assertThat(values.get(first)).isNull();
        values.put(first, "one");
        assertThat(values.get(second)).isNull();
        values.remove(second);
        assertThat(values.get(first)).isEqualTo("one");
        values.put(first, "updated");
        values.put(second, "two");
        assertThat(values.get(first)).isEqualTo("updated");
        assertThat(values.get(second)).isEqualTo("two");
        values.remove(first);
        assertThat(values.get(first)).isNull();
        assertThat(values.get(second)).isEqualTo("two");
        values.put(second, null);
        assertThat(values.get(second)).isNull();
    }

    @Test
    public void assignmentToTheConditionInvalidatesOnlyThatCondition() {
        BlockStmt body = StaticJavaParser.parseBlock("""
                {
                    if (enabled) {
                        value = new Object();
                        enabled = false;
                        loaded = true;
                    }
                }
                """);
        FlowAccesses accesses = new FlowAccesses(body, Set.of());
        BranchCorrelations correlations = new BranchCorrelations(accesses, Map.of("loaded", "boolean"));
        IfStmt branch = body.getStatement(0).asIfStmt();
        FlowState thenState = new FlowState();
        thenState.assign("value", FlowValue.notNull("created", branch));
        thenState.assign("loaded", FlowValue.number(1, 1));
        FlowState elseState = new FlowState();
        elseState.assign("value", FlowValue.nullValue("initial", branch));
        elseState.assign("loaded", FlowValue.number(0, 0));
        FlowState joined = new FlowState();
        joined.assign("value", FlowValue.maybeNull("unknown", branch));

        correlations.correlate(branch, thenState, elseState, joined);
        joined.applyCondition("enabled", true);
        assertThat(joined.get("value").isNullish()).isTrue();
        joined.applyCondition("loaded", true);
        assertThat(joined.get("value").isNotNull()).isTrue();
    }

    @Test
    public void onlyASingleGuardedCreationCanBeReusedInFinally() {
        assertThat(valueAfterGuardedTry("").isNotNull()).isTrue();
        assertThat(valueAfterGuardedTry("timer = null;").isNullish()).isTrue();
        assertThat(valueAfterGuardedTry("enabled = false;").isNullish()).isTrue();
    }

    public FlowValue valueAfterGuardedTry(String additionalStatement) {
        BlockStmt body = StaticJavaParser.parseBlock("""
                {
                    try {
                        if (enabled) {
                            timer = new Object();
                        }
                        %s
                    } finally {
                        if (enabled) {
                            timer.toString();
                        }
                    }
                }
                """.formatted(additionalStatement));
        TryStmt guarded = body.getStatement(0).asTryStmt();
        FlowState handler = new FlowState();
        handler.assign("timer", FlowValue.maybeNull("unknown", guarded));
        BranchCorrelations correlations = new BranchCorrelations(new FlowAccesses(body, Set.of()), Map.of());
        correlations.correlateGuardedStart(guarded, handler);
        handler.applyCondition("enabled", true);
        return handler.get("timer");
    }
}
