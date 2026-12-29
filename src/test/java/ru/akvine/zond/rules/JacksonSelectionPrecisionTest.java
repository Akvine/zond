package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.InheritedRenderingPrecisionTest.Example;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class JacksonSelectionPrecisionTest {
    public static Example example(String annotations, String attributes, String methods) {
        return new Example("""
                    %s public static class Child {
                        @JsonProperty public String status;
                        %s String password;
                        public String email;
                        public Child(String text, String key, String address) {
                            this.status = text;
                            this.password = key;
                            this.email = address;
                        }
                        %s
                    }
                """.formatted(annotations, attributes, methods));
    }

    @Test
    public void actualJsonVisibilityAndAliasesMatchTheReport(@TempDir Path temp) throws Exception {
        List<Example> samples = new ArrayList<>();
        for (String access : List.of("NONE", "PUBLIC_ONLY", "NON_PRIVATE", "PROTECTED_AND_PUBLIC", "ANY")) {
            for (String modifier : List.of("public", "protected", "", "private")) {
                samples.add(example("@JsonAutoDetect(fieldVisibility=JsonAutoDetect.Visibility." + access + ")",
                        modifier, ""));
                samples.add(example("@JsonAutoDetect(getterVisibility=JsonAutoDetect.Visibility." + access + ")",
                        "private", modifier + " String getPassword() { return password; }"));
            }
        }
        for (String directive : List.of("@JsonIgnoreProperties(\"password\")", "@JsonIgnoreProperties(\"key\")",
                "@JsonIncludeProperties(\"status\")", "@JsonIncludeProperties({\"email\", \"key\"})",
                "@JsonIgnoreProperties(value=\"key\", allowGetters=true)")) {
            samples.add(example(directive, "@JsonProperty(\"key\") private", ""));
            samples.add(example(directive, "private", "@JsonGetter(\"key\") public String getPassword() { return password; }"));
        }
        for (String attribute : List.of("@JsonIgnore", "@JsonIgnore(false)", "@JsonProperty",
                "@JsonProperty(access=JsonProperty.Access.READ_ONLY)",
                "@JsonProperty(access=JsonProperty.Access.WRITE_ONLY)")) {
            samples.add(example("", attribute + " public", ""));
            samples.add(example("", "private", attribute + " public String getPassword() { return password; }"));
            samples.add(example("", "public", attribute + " public void setPassword(String key) { password = key; }"));
        }
        InheritedRenderingPrecisionTest.check(temp, samples, false);
    }

    @Test
    public void projectionsFollowReadsThroughComputedGettersAndJsonValue(@TempDir Path temp) throws Exception {
        List<Example> samples = new ArrayList<>();
        for (String expression : List.of("status", "email", "password", "password + email")) {
            for (String attribute : List.of("private", "public", "@JsonIgnore public")) {
                for (String method : List.of("public String getIdentity()", "@JsonGetter(\"text\") public String show()",
                        "@JsonValue public String show()", "@JsonValue(false) public String show()",
                        "@JsonIgnore public String getIdentity()")) {
                    samples.add(example("", attribute, method + " { return " + expression + "; }"));
                }
                samples.add(example("", attribute, "public String getView() { return build(); } "
                        + "public String build() { return " + expression + "; }"));
            }
        }
        samples.add(example("", "@JsonValue private", ""));
        samples.add(example("", "private", "public int getSize() { return password.length(); }"));
        samples.add(example("", "private", "public static String getView() { return \"active\"; }"));
        samples.add(example("", "@JsonIgnore private", "@JsonProperty public String getPassword() { return password; }"));
        samples.add(example("", "@JsonProperty private", "@JsonIgnore public String getPassword() { return status; }"));
        InheritedRenderingPrecisionTest.check(temp, samples, false);
    }
}
