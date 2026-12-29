package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.EqualsInstanceofInHierarchyRule;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

public class EqualityRuntimePrecisionTest {
    private static final String PATTERN = "if (!(obj instanceof Base other)) { return false; } ";
    private static final String CAST = "if (!(obj instanceof Base)) { return false; } Base other = (Base) obj; ";
    private static final String EQUAL = "return obj instanceof Base other && id == other.id;";
    private static final String CHECK = "return obj instanceof Base other && other.canEqual(this) && id == other.id;";
    private static final String CHILD = "return value instanceof Child;";
    private static final String WIDE = "return value instanceof Base;";
    private static final String SAMPLE = """
            package sample;
            public class Sample {
                public static class Base {
                    public int id;
                    public boolean canEqual(Object value) { return value instanceof Base; }
                    public boolean equals(Object obj) {
                        %s
                        %s
                    }
                    public int hashCode() { return id; }
                }
                public static class Child extends Base {
                    public boolean canEqual(Object value) { %s }
                    public boolean equals(Object obj) { %s }
                    public int hashCode() { return id; }
                }
                public static boolean asymmetric() {
                    Base left = new Base();
                    Child right = new Child();
                    left.id = 5;
                    right.id = 5;
                    return left.equals(right) != right.equals(left);
                }
            }
            """;

    public record Contract(String safe, String broken, String child, String permissive) {
        public Contract(String safe, String broken) {
            this(safe, broken, CHILD, CHILD);
        }

        public static Contract child(String guard, String permissive) {
            return new Contract(CHECK, CHECK, guard, permissive);
        }
    }

    public static List<Contract> comparisons() {
        return List.of(
                new Contract(CHECK, EQUAL),
                new Contract(PATTERN + "if (!other.canEqual(this)) { return false; } return other.id == id;",
                        PATTERN + "if (!canEqual(other)) { return false; } return other.id == id;"),
                new Contract(CAST + "if (!other.canEqual(this)) { return false; } return other.id == id;",
                        CAST + "if (!canEqual(other)) { return false; } return other.id == id;"),
                new Contract(PATTERN + "return other.canEqual(this) && id == other.id;",
                        PATTERN + "return other.canEqual(this) || id == other.id;"),
                new Contract(CAST + "return other.canEqual(this) && id == other.id;",
                        CAST + "return id == other.id;"),
                new Contract("return obj instanceof Base other && id == other.id && other.canEqual(this);",
                        "return obj instanceof Base other && id == other.id && canEqual(other);"),
                new Contract(PATTERN + "if (other.canEqual(this)) { return id == other.id; } return false;",
                        PATTERN + "if (!other.canEqual(this)) { return id == other.id; } return false;"),
                new Contract("return obj instanceof Base && ((Base) obj).canEqual(this) && id == ((Base) obj).id;",
                        "return obj instanceof Base && ((Base) obj).canEqual(obj) && id == ((Base) obj).id;"),
                new Contract(PATTERN + "if (!other.canEqual(this) || id != other.id) { return false; } return true;",
                        PATTERN + "if (!other.canEqual(this) && id != other.id) { return false; } return true;"),
                new Contract(PATTERN + "if (other.canEqual(this) && id == other.id) { return true; } return false;",
                        PATTERN + "if (other.canEqual(this) || id == other.id) { return true; } return false;"),
                new Contract("return obj instanceof Base other ? other.canEqual(this) && id == other.id : false;",
                        "return obj instanceof Base other ? id == other.id : false;"),
                new Contract(PATTERN + "Base copy = other; return copy.canEqual(this) && id == other.id;",
                        PATTERN + "Base copy = this; return copy.canEqual(this) && id == other.id;"),
                new Contract(PATTERN + "boolean ok = other.canEqual(this); return ok && id == other.id;",
                        PATTERN + "java.util.function.BooleanSupplier test = () -> other.canEqual(this); return id == other.id;"),
                new Contract("return obj instanceof Base other && getClass() == obj.getClass() && id == other.id;",
                        "Class<?> label = getClass(); " + EQUAL),
                new Contract("if (obj == null || getClass() != obj.getClass()) { return false; } return id == ((Base) obj).id;",
                        "if (obj == null || getClass() != Base.class) { return false; } " + EQUAL),
                new Contract("return obj instanceof Base other && obj.getClass().equals(getClass()) && id == other.id;",
                        "return obj instanceof Base other && getClass().equals(Base.class) && id == other.id;"),
                new Contract("if (obj == null || !getClass().equals(obj.getClass())) { return false; } " + EQUAL,
                        "if (obj == null) { return false; } String label = obj.getClass().getName(); " + EQUAL),
                new Contract("if (obj == null || obj.getClass() != getClass()) { return false; } " + EQUAL,
                        "boolean debug = obj != null && obj.getClass() == getClass(); " + EQUAL),
                new Contract("return obj instanceof Base other && this.getClass() == other.getClass() && id == other.id;",
                        "Runnable debug = () -> getClass(); " + EQUAL),
                new Contract(PATTERN + "if (!other.canEqual(this)) { return false; } return true;",
                        PATTERN + "if (other.canEqual(this)) { return false; } return true;"),
                Contract.child("if (value instanceof Child) { return true; } return false;", WIDE),
                Contract.child("return value != null && value.getClass() == getClass();",
                        "return value != null && value.getClass() == Base.class;"),
                Contract.child("if (!(value instanceof Child)) { return false; } return true;",
                        "if (!(value instanceof Base)) { return false; } return true;"),
                Contract.child("return value != null && value instanceof Child;", "return value != null && value instanceof Base;"),
                Contract.child(CHILD, "return value instanceof Child || true;"),
                Contract.child(CHILD, "return true;"));
    }

    @Test
    public void verifiesBothDirectionsOfEqualsAgainstTheJvm(@TempDir Path folder) throws Exception {
        Map<String, String> samples = new LinkedHashMap<>();
        for (String identity : List.of("", "if (obj == this) { return true; }")) {
            for (String equality : List.of("return obj instanceof Child other && id == other.id;",
                    "return obj != null && obj.getClass() == getClass() && id == ((Child) obj).id;")) {
                for (Contract contract : comparisons()) {
                    add(samples, identity, equality, contract.safe(), contract.child(), "Safe");
                    add(samples, identity, equality, contract.broken(), contract.permissive(), "Broken");
                }
            }
        }
        List<Violation> findings = RuleTests.checkProject(new EqualsInstanceofInHierarchyRule(), samples);
        Set<String> files = findings.stream().map(issue -> issue.file().getFileName().toString()).collect(Collectors.toSet());
        assertThat(files).hasSize(findings.size());
        try (URLClassLoader loader = RuntimeSamples.compile(folder, samples)) {
            for (String path : samples.keySet()) {
                String filename = Path.of(path).getFileName().toString();
                Class<?> sample = loader.loadClass("sample." + filename.replace(".java", ""));
                boolean asymmetric = (boolean) sample.getMethod("asymmetric").invoke(null);
                assertThat(asymmetric).as(path).isEqualTo(filename.endsWith("Broken.java"));
                assertThat(files.contains(filename)).as(samples.get(path)).isEqualTo(asymmetric);
            }
        }
    }

    public static void add(Map<String, String> samples, String identity, String equality,
                           String base, String child, String suffix) {
        String name = "Check" + samples.size() + suffix;
        String code = SAMPLE.formatted(identity, base, child, equality)
                .replace("Sample", name).replace("Base", name + "Base").replace("Child", name + "Child");
        samples.put("sample/" + name + ".java", code);
    }

    @Test
    public void lombokCanEqualRequiresAnActualRejection() {
        String code = """
                @Data class Base { int id; }
                class Child extends Base {
                    public boolean equals(Object obj) { return obj instanceof Child && super.equals(obj); }
                    public boolean canEqual(Object value) { %s }
                }
                """;
        for (Contract contract : comparisons()) {
            if (!contract.child().equals(contract.permissive())) {
                assertThat(RuleTests.check(new EqualsInstanceofInHierarchyRule(), code.formatted(contract.child()))).isEmpty();
                assertThat(RuleTests.check(new EqualsInstanceofInHierarchyRule(), code.formatted(contract.permissive()))).hasSize(1);
            }
        }
    }
}
