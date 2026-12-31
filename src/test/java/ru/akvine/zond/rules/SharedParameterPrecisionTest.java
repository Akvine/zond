package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class SharedParameterPrecisionTest {
    public static List<String> selected(String code) {
        List<SourceFile> files = RuleTests.project(Map.of("Client.java",code));
        MethodCallExpr call = files.getFirst().nodesOf(MethodCallExpr.class).stream()
                .filter(candidate -> candidate.getNameAsString().equals("load")).findFirst().orElseThrow();
        CallGraph graph = CallGraph.of(files);
        return graph.declarationOf(call).map(MethodDeclaration::getParameters).stream()
                .flatMap(List::stream).map(parameter -> LocalTypes.typeName(parameter.getType())).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Pageable", "RequestContext", "Map<String,Context>", "Context[]", "java.time.Clock"})
    public void unknownCommonReferenceDoesNotObscureTheDistinguishingArgument(String type) {
        String code = """
                class Client {
                    Gateway gateway;
                    public void run(){ gateway.load(input(),"active",other()); }
                }
                interface Gateway {
                    public void load(%1$s arg, int id, Context context);
                    public void load(%1$s arg, String id, Context context);
                }
                """.formatted(type);
        assertThat(selected(code)).hasSize(3).element(1).isEqualTo("String");
        assertThat(selected(code.replace("\"active\"", "1"))).hasSize(3).element(1).isEqualTo("int");
    }

    @Test
    public void appliesWideningAndNullSpecificityInRepeatedOverloads() {
        String code = """
                class Client {
                    public void run(){ load(1, context(), null); }
                    public void load(long value, RequestContext request, String tag){}
                    public void load(double value, RequestContext request, CharSequence tag){}
                }
                """;
        assertThat(selected(code)).containsExactly("long","RequestContext","String");
    }

    @Test
    public void avoidsChoosingBetweenDifferentUnknownTypesOrIncomparableWinners() {
        String code = """
                class Client {
                    public void run(){ load(input(), 1); }
                    public void load(RequestContext tag, long value){}
                    public void load(OtherContext tag, int value){}
                }
                """;
        assertThat(selected(code)).isEmpty();
        assertThat(selected(code.replace("OtherContext","RequestContext").replace("int value","Integer value"))).isEmpty();
    }

    @Test
    public void leavesVariableArityAndGenericInferenceToTheFullResolver() {
        String template = """
                class Client {
                    public void run(){ load(1, context()); }
                    public %1$s void load(int value, %2$s request){}
                    public %1$s void load(String value, %2$s request){}
                }
                """;
        assertThat(selected(template.formatted("","Context..."))).isEmpty();
        assertThat(selected(template.formatted("<T>","T"))).isEmpty();
    }

    @Test
    public void resolvesStaticCallsWithALibraryParameterOutsideTheClasspath() {
        String code = """
                import org.springframework.data.domain.Pageable;
                import org.springframework.data.domain.PageRequest;
                class Client {
                    public void run(){ Fetch.load(PageRequest.of(0,10),1); }
                }
                class Fetch {
                    public static void load(Pageable p, String id){}
                    public static void load(Pageable p, long id){}
                }
                """;
        assertThat(selected(code)).containsExactly("Pageable","long");
        assertThat(selected(code.replace("),1);", "),\"x\");"))).containsExactly("Pageable","String");
    }
}
