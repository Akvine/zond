package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.codesmell.BooleanFlagParameterRule;
import ru.akvine.zond.rules.codesmell.LargeClassRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ClassResponsibilityPrecisionTest {
    private final BooleanFlagParameterRule flags = new BooleanFlagParameterRule();

    @Test
    public void pureAccessorsDoNotCreateThirtyIndependentOperations() {
        StringBuilder text = new StringBuilder("class Data {\n");
        for (int i = 0; i < 16; i++) {
            text.append("private int f").append(i).append(";\n")
                    .append("public int getF").append(i).append("() { return f").append(i).append("; }\n")
                    .append("public void setF").append(i).append("(int value) { this.f").append(i).append(" = value; }\n");
        }
        String source = text.append("}").toString();
        LargeClassRule rule = new LargeClassRule();
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("return f2;", "return calculate(f2);"))).containsExactly(1);
        assertThat(RuleTests.lines(rule, source.replace("this.f2 =", "check(value); this.f2 ="))).containsExactly(1);
        assertThat(RuleTests.lines(rule, source.replace("return f2;", "return f2++;"))).containsExactly(1);
    }

    @Test
    public void bindingAssertionsVarargsAndWrittenValuesAreNotModeSwitches() {
        String source = """
                interface Queries {
                    void search(String key, @Param("selected") boolean selected);
                    void put(String key, @RequestParam("stopped") boolean state);
                }
                class Flags {
                    public void configure(Factory target, @Value("setting") boolean enabled) { target.use(enabled); }
                    public void save(Data dto, boolean selected) { dto.setSelected(selected); }
                    public void update(Query query, boolean selected) { query.setParameter("selected", selected); }
                    public void require(boolean valid, String message) { if (!valid) { throw new Error(message); } }
                    public void collect(int group, boolean... states) { store(group, states); }
                    public void run(Data dto, boolean save) { if (save) { insert(dto); } }
                    public void both(Data dto, boolean mode) { dto.setMode(mode); if (mode) { send(dto); } }
                    public void unknown(Data dto, boolean mode) { gateway.forward(dto, mode); }
                }
                """;
        assertThat(RuleTests.lines(flags, source)).containsExactly(11, 12, 13);
    }

    @Test
    public void distinguishInterfaceDataContractFromImplementationThatBranches() {
        String source = """
                interface Writer { void save(Data dto, boolean chosen); }
                class First implements Writer {
                    public void save(Data dto, boolean chosen) { dto.setSelected(chosen); }
                }
                class Second implements Writer {
                    public void save(Data dto, boolean chosen) { dto.setActive(chosen); }
                    public void save(String dto, boolean chosen) { if (chosen) { process(dto); } }
                }
                """;
        assertThat(RuleTests.lines(flags, source)).containsExactly(7);
        String modes = source.replace("dto.setActive(chosen);", "if (chosen) { process(dto); }");
        assertThat(RuleTests.lines(flags, modes)).containsExactly(1, 7);
    }

    @Test
    public void followForwardedModeThroughBuilderButAcceptSimpleAtomicWrites() {
        String source = """
                interface Queries { void read(String query, boolean silent); }
                class QueryImpl implements Queries {
                    public void read(String query, boolean silent) {
                        new Options().silent(silent).execute(query);
                    }
                }
                class Options {
                    private boolean silent;
                    public Options silent(boolean value) { this.silent = value; return this; }
                    public void execute(String query) { if (!silent) { warn(query); } }
                }
                class Metrics {
                    private AtomicBoolean enabled;
                    public void update(String id, boolean value) { this.enabled.set(value); }
                }
                """;
        assertThat(RuleTests.lines(flags, source)).containsExactly(1);
    }

    @Test
    public void inspectTheDestinationWhenItIsPartOfTheProject() {
        String source = """
                class Api {
                    private Gateway gateway;
                    public void send(String id, boolean selected) { gateway.update(id, selected); }
                }
                class Gateway {
                    public void update(String id, boolean enabled) { query.setParameter("enabled", enabled); }
                }
                """;
        assertThat(RuleTests.lines(flags, source)).isEmpty();
        assertThat(RuleTests.lines(flags, source.replace("query.setParameter(\"enabled\", enabled);",
                "if (enabled) { send(id); }"))).containsExactly(3, 6);
    }

    @Test
    public void modeMayControlTheConsumerThroughAGetterOrAnArray() {
        String program = """
                public class Options {
                    private boolean[] flags;
                    public Options enabled(Integer key, boolean... values) {
                        this.flags = values;
                        return this;
                    }
                    public boolean[] values() { return flags; }
                }
                public class Extended extends Options {}
                public class Builder {
                    public Options configure(int id, boolean enabled) {
                        return new Extended().enabled(id, false, enabled);
                    }
                }
                public class Runner {
                    public int process(Options options) {
                        %s
                    }
                }
                """;
        for (String action : List.of("if (options.values()[1]) { return 1; } return 0;",
                "boolean[] local = options.values(); return local[1] ? 1 : 0;",
                "for (boolean active : options.values()) { if (!active) { return 1; } } return 0;")) {
            assertThat(RuleTests.lines(flags, program.formatted(action))).as(action).containsExactly(11);
        }
        for (String data : List.of("return options.values().length;",
                "for (boolean value : options.values()) { save(value); } return 0;",
                "if (options.values() == null) { return 1; } return 0;")) {
            assertThat(RuleTests.lines(flags, program.formatted(data))).as(data).isEmpty();
        }
    }

    @Test
    public void getterFromAnotherOwnerDoesNotDefineThisFieldAsAMode() {
        String source = """
                public class Data {
                    private Boolean state;
                    public Data configure(Boolean value) { this.state = value; return this; }
                    public Boolean getState() { return state; }
                }
                public class Options {
                    private Boolean state;
                    public Boolean getState() { return state; }
                }
                public class Service {
                    public Data update(int id, Boolean value) { return new Data().configure(value); }
                    public int status(Options flags) { return Boolean.TRUE.equals(flags.getState()) ? 1 : 0; }
                }
                """;
        assertThat(RuleTests.lines(flags, source)).isEmpty();
        assertThat(RuleTests.lines(flags, source.replace("status(Options flags)", "status(Data flags)"))).containsExactly(11);
    }
}
