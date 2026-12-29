package ru.akvine.zond.rules;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedConfigPropertyRule;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SpringCollectionBindingRuntimeTest {
    public record Client(int limit, Duration timeout) {
    }

    public record Routes(Map<String, Client> routes) {
    }

    public record IntegerMap(Map<String, Integer> routes) {
    }

    public record DurationMap(Map<String, Duration> routes) {
    }

    public record ClientLists(Map<String, List<Client>> routes) {
    }

    public record IntegerLists(Map<String, List<Integer>> routes) {
    }

    public record Groups(List<Map<String, Client>> routes) {
    }

    public record NestedList(List<List<Integer>> routes) {
    }

    public record RegionalClients(Map<String, Map<String, Client>> routes) {
    }

    public record RegionalLimits(Map<String, Map<String, Integer>> routes) {
    }

    public record NumberSet(Set<Integer> routes) {
    }

    public record IndexedArray(Integer[] routes) {
    }

    public record Numbers(List<Integer> values) {
    }

    public record UniqueNumbers(Set<Integer> values) {
    }

    public record PrimitiveArray(int[] values) {
    }

    public record Flags(List<Boolean> values) {
    }

    public record Timeouts(List<Duration> values) {
    }

    public record TimeoutArray(Duration[] values) {
    }

    public record Ids(Long[] values) {
    }

    public record Amounts(Collection<Integer> values) {
    }

    public record Input(Class<?> type, String key, String valid, String invalid) {
        public Object bind(String value) {
            Binder binder = new Binder(new MapConfigurationPropertySource(Map.of("app." + key, value)));
            return binder.bind("app", type).get();
        }

        public List<Violation> scan(String value) {
            java.lang.reflect.RecordComponent component = type.getRecordComponents()[0];
            String fieldType = component.getGenericType().getTypeName().replace(Client.class.getName(), "Client");
            String app = """
                    import java.time.Duration;
                    @ConfigurationProperties("app") record Settings(%s %s) {}
                    record Client(int limit, Duration timeout) {}
                    @@application.properties
                    app.%s=%s
                    """.formatted(fieldType, component.getName(), key, value);
            return new UnusedConfigPropertyRule().checkContext(EnterpriseSamples.sample(app));
        }
    }

    public static Stream<Input> properties() {
        return Stream.of(
                new Input(Routes.class, "routes[eu].limit", "5", "broken"),
                new Input(Routes.class, "routes[eu.west].timeout", "1s", "broken"),
                new Input(Routes.class, "routes.[eu.west].limit", "4", "broken"),
                new Input(Routes.class, "routes[0].limit", "3", "broken"),
                new Input(Routes.class, "routes[/partner/v1].limit", "3", "broken"),
                new Input(Routes.class, "routes.east.timeout", "1s", "broken"),
                new Input(IntegerMap.class, "routes[eu.west]", "3", "broken"),
                new Input(DurationMap.class, "routes.primary", "1s", "broken"),
                new Input(IntegerMap.class, "routes[123]", "3", "broken"),
                new Input(ClientLists.class, "routes.east[0].limit", "5", "broken"),
                new Input(ClientLists.class, "routes[eu.west][0].timeout", "1s", "broken"),
                new Input(IntegerLists.class, "routes[blue][0]", "3", "broken"),
                new Input(Groups.class, "routes[0].blue.limit", "5", "broken"),
                new Input(Groups.class, "routes[0][blue].limit", "5", "broken"),
                new Input(NestedList.class, "routes[0][0]", "3", "broken"),
                new Input(RegionalClients.class, "routes.blue.east.timeout", "1s", "broken"),
                new Input(RegionalClients.class, "routes[blue][east].limit", "3", "broken"),
                new Input(RegionalLimits.class, "routes.blue.east", "3", "broken"),
                new Input(NumberSet.class, "routes[0]", "3", "broken"),
                new Input(IndexedArray.class, "routes[0]", "3", "broken"),
                new Input(Numbers.class, "values", "1,2,3", "1,x,3"),
                new Input(UniqueNumbers.class, "values", "3,4", "3,unknown"),
                new Input(PrimitiveArray.class, "values", "1,2", "1,bad"),
                new Input(Flags.class, "values", "true,false", "true,maybe"),
                new Input(Timeouts.class, "values", "2s,3s", "2s,later"),
                new Input(TimeoutArray.class, "values", "2s,3s", "2s,later"),
                new Input(Ids.class, "values", "2,3", "2,late"),
                new Input(Amounts.class, "values", "1,2", "1,late"));
    }

    @ParameterizedTest
    @MethodSource("properties")
    public void actualSpringBinderAcceptsOnlyTheValidValue(Input input) {
        assertThat(input.bind(input.valid())).isNotNull();
        assertThatThrownBy(() -> input.bind(input.invalid())).isInstanceOf(BindException.class);
    }

    @ParameterizedTest
    @MethodSource("properties")
    public void checkTheSameTypeAndValueWithStaticAnalysis(Input input) {
        assertThat(input.scan(input.valid())).isEmpty();
        assertThat(input.scan(input.invalid())).singleElement().satisfies(issue -> {
            assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.MAJOR);
            assertThat(issue.message()).doesNotContain(input.invalid());
        });
    }
}
