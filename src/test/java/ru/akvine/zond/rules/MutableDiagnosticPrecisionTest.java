package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

public class MutableDiagnosticPrecisionTest {
    private static final String EXAMPLE = """
            import java.util.*;
            import lombok.Data;
            import lombok.ToString;
            class Work {
                public record Login(String password, String state) {}
                public record Label(String text) {}
                @Data public static class Form {
                    private String password;
                    private String email;
                    private String status;
                }
                @Data public static class Hidden {
                    @ToString.Exclude private String password;
                }
                public void write(org.slf4j.Logger log, String status, String password, String email,
                                  boolean flag, String key, int index, ObjectMapper mapper) {
                    %s
                }
            }
            """;
    private static final String MAP = "Map<String,String> m = new HashMap<>(); m.put(\"a\",password); ";
    private static final String LIST = "List<String> entries = new ArrayList<>(); entries.add(password); ";
    private static final String TEXT = "StringBuilder b = new StringBuilder(); b.append(password); ";

    public static Stream<Arguments> containers() {
        return Stream.of(
                arguments(TEXT + "if(flag){ b.setLength(0); } log.info(b.toString());",
                        TEXT + "b.setLength(0); log.info(b.toString());"),
                arguments(TEXT + "StringBuilder alias=b; log.info(\"{}\",alias);",
                        TEXT + "StringBuilder alias=b; alias.setLength(0); log.info(\"{}\",b);"),
                arguments("StringBuffer b=new StringBuffer(); b.append(status).append(password); log.info(b.toString());",
                        "StringBuffer b=new StringBuffer(); log.info(b.toString()); b.append(password);"),
                arguments(MAP + "m.put(\"b\",status); log.info(\"{}\",m);",
                        MAP + "m.put(\"a\",status); log.info(\"{}\",m);"),
                arguments(MAP + "if(flag){m.clear();} log.info(\"{}\",m);",
                        MAP + "m.clear(); log.info(\"{}\",m);"),
                arguments(MAP + "m.put(\"b\",status);log.info(m.get(\"a\"));",
                        MAP + "m.put(\"b\",status);log.info(m.get(\"b\"));"),
                arguments(MAP + "log.info(\"{}\",m.values());", MAP + "log.info(\"{}\",m.keySet());"),
                arguments(MAP + "m.remove(\"b\"); log.info(\"{}\",m);", MAP + "m.remove(\"a\"); log.info(\"{}\",m);"),
                arguments(MAP + "Map<String,String> alias=m; log.info(alias.get(key));",
                        MAP + "Map<String,String> alias=m; alias.put(\"a\",status);log.info(m.get(\"a\"));"),
                arguments("log.info(Map.of(\"a\",password,\"b\",status).get(\"a\"));",
                        "log.info(Map.of(\"a\",password,\"b\",status).get(\"b\"));"),
                arguments("log.info(Map.of(\"k\",status).getOrDefault(\"missing\",password));",
                        "log.info(Map.of(\"k\",status).getOrDefault(\"k\",password));"),
                arguments("Map<String,String> m=Map.of(password,status);log.info(\"{}\",m.keySet());",
                        "Map<String,String> m=Map.of(password,status);log.info(\"{}\",m.values());"),
                arguments(LIST + "entries.add(status);log.info(entries.get(0));",
                        LIST + "entries.add(status);log.info(entries.get(1));"),
                arguments(LIST + "entries.add(status);entries.set(1,status);log.info(\"{}\",entries);",
                        LIST + "entries.set(0,status);log.info(\"{}\",entries);"),
                arguments(LIST + "entries.add(status);log.info(entries.getFirst());",
                        LIST + "entries.add(status);log.info(entries.getLast());"),
                arguments("log.info(List.of(status,password).get(1));","log.info(List.of(status,password).get(0));"),
                arguments("String[] data={password,status};log.info(data[0]);",
                        "String[] data={password,status};log.info(data[1]);"),
                arguments("String[] data=new String[1]; data[0]=password;log.info(data[0]);",
                        "String[] data=new String[1]; data[0]=password;data[0]=status;log.info(data[0]);"),
                arguments("String[] data={password,status};log.info(data[index]);",
                        "String[] data={password,status};data[0]=null;log.info(data[index]);"),
                arguments("Map<String,String> m=new HashMap<>();if(flag){m.put(key,password);log.info(\"{}\",m);}",
                        "Map<String,String> m=new HashMap<>();if(flag){m.put(key,password);}else{log.info(\"{}\",m);}"));
    }

    @ParameterizedTest
    @MethodSource("containers")
    public void selectsTheStateAtThePointOfOutput(String unsafe, String safe) {
        assertPair(new SensitiveDataLoggingRule(), unsafe, safe);
    }

    @Test
    public void contactList() {
        String list = "List<String> contacts=new ArrayList<>(); contacts.add(email);";
        assertPair(new PersonalDataLoggingRule(), list + "log.info(\"{}\",contacts);",
                list + "contacts.clear();log.info(\"{}\",contacts);");
    }

    public static Stream<Arguments> objects() {
        String form = "Form form=new Form(); ";
        String update = form + "form.setPassword(password); ";
        String print = "log.info(\"{}\",form);";
        return Stream.of(
                arguments("log.info(\"{}\",new Login(password,status));",
                        "log.info(\"{}\",new Login(\"***\",status));"),
                arguments("log.info(\"{}\",new Login(password,status));",
                        "log.info(\"{}\",new Login(null,status));"),
                arguments("log.info(\"{}\",new Label(password));", "log.info(\"{}\",new Label(status));"),
                arguments(update + print, form + "form.setPassword(\"[redacted]\");" + print),
                arguments(update + "if(flag){form.setPassword(null);}" + print,
                        update + "form.setPassword(null);" + print),
                arguments(update + print, form + print + "form.setPassword(password);"),
                arguments(update + "Form alias=form;" + print,
                        update + "Form alias=form;alias.setPassword(null);" + print),
                arguments(update + "log.info(form.getPassword());",
                        update + "form.setPassword(null);log.info(form.getPassword());"),
                arguments(form + "form.password=password; log.info(form.password);",
                        form + "form.password=null; log.info(form.password);"),
                arguments(form + "form.setStatus(password);" + print,
                        "Hidden form=new Hidden();form.setPassword(password);" + print),
                arguments(update + "log.info(mapper.writeValueAsString(form));",
                        form + "log.info(mapper.writeValueAsString(form));"),
                arguments("Login login=new Login(password,status);log.info(login.password());",
                        "Login login=new Login(null,status);log.info(login.password());"),
                arguments(form + "fillUnknown(form);" + print, form + print));
    }

    @ParameterizedTest
    @MethodSource("objects")
    public void restrictsVisibleFieldsToTheActualInstance(String unsafe, String safe) {
        assertPair(new SensitiveDataLoggingRule(), unsafe, safe);
    }

    @Test
    public void contactBelongsToOneForm() {
        String setup = "Form form=new Form();Form other=new Form();other.setEmail(email);";
        assertPair(new PersonalDataLoggingRule(), setup + "log.info(\"{}\",other);",
                setup + "log.info(\"{}\",form);");
    }

    @Test
    public void resolvesSimpleConstructorsAndSettersByTheirDeclarations() {
        String sample = """
                class Box {
                    private String password;
                    public Box(String state, String input) { this.password=input; }
                    public void setPassword(String value) { this.password=value; }
                    public String toString() { return password; }
                }
                class Work {
                    public void run(org.slf4j.Logger log, String password, String state) {
                        Box target = new Box(state,password);
                        log.info("{}",target);
                        target.setPassword(null);
                        log.info("{}",target);
                        Box other = new Box(password,null);
                        log.info("{}",other);
                    }
                }
                """;
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), sample)).containsExactly(10);
    }

    public static void assertPair(ProjectRule rule, String unsafe, String safe) {
        assertThat(RuleTests.check(rule, EXAMPLE.formatted(unsafe))).as(unsafe).hasSize(1);
        assertThat(RuleTests.check(rule, EXAMPLE.formatted(safe))).as(safe).isEmpty();
    }
}
