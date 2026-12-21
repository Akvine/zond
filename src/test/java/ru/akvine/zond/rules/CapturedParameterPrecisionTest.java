package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedCodeRule;
import ru.akvine.zond.rules.support.LocalTypes;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class CapturedParameterPrecisionTest {
    @Test
    public void anonymousMethodsCaptureTheParametersOfThePrivateFactory() {
        List<Violation> findings = RuleTests.check(new UnusedCodeRule(), """
                class Factory {
                    public Object create() { return handler("x", new Counter(), true, "old"); }
                    private Object handler(String type, Counter calls, boolean failing, String redundant) {
                        return new Handler() {
                            public String type() { return type; }
                            public void accept() {
                                calls.increment();
                                if (failing) {
                                    throw new IllegalStateException();
                                }
                            }
                        };
                    }
                }
                """);
        assertThat(findings).singleElement().satisfies(item -> assertThat(item.message()).contains("'redundant'"));
    }

    @Test
    public void innerParameterAndInnerFieldWinOverOuterParameters() {
        List<Violation> findings = RuleTests.check(new UnusedCodeRule(), """
                class Factory {
                    public Object create() { return make("x", "y"); }
                    private Object make(String label, String key) {
                        return new Handler() {
                            String key = "test";
                            public String label(String label) { return label + key; }
                        };
                    }
                }
                """);
        assertThat(findings).extracting(Violation::message).hasSize(2)
                .anyMatch(message -> message.contains("'label'"))
                .anyMatch(message -> message.contains("'key'"));
    }

    @Test
    public void localClassesAndNestedCallbacksDistinguishEnclosingFieldAndCapturedLocal() {
        SourceFile source = RuleTests.parse(Path.of("Sample.java"), """
                class Sample {
                    long id;
                    public void build(String id) {
                        class Inner {
                            public Runnable run() {
                                return new Runnable() {
                                    public void run() { consume(id, Sample.this.id); }
                                };
                            }
                        }
                    }
                }
                """);
        MethodCallExpr call = source.nodesOf(MethodCallExpr.class).getFirst();
        assertThat(LocalTypes.typeOf(call.getArgument(0))).contains("String");
        assertThat(LocalTypes.typeOf(call.getArgument(1))).contains("long");
    }
}
