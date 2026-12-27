package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;

public final class JupiterContracts {
    private JupiterContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(1233,
                        "src/test/java/BatchTest.java",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @BeforeAll public void configure() {} @Test public void orders() {} }",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @BeforeAll public static void configure() {} @Test public void orders() {} }"),
                file(1234,
                        "src/test/java/BatchTest.java",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @ParameterizedTest public void read(int id) {} }",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @ParameterizedTest @ValueSource(ints = {1, 2}) public void read(int id) {} }"),
                file(1235,
                        "src/test/java/BatchTest.java",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @ParameterizedTest @MethodSource(\"users\") public void check(String user) {} public String[] users() { return new String[]{\"ann\"}; } }",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @ParameterizedTest @MethodSource(\"users\") public void check(String user) {} public static String[] users() { return new String[]{\"ann\"}; } }"),
                file(1236,
                        "src/test/java/BatchTest.java",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @RepeatedTest(0) public void transfer() {} }",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @RepeatedTest(2) public void transfer() {} }"),
                file(1237,
                        "src/test/java/BatchTest.java",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @ParameterizedTest @NullSource public void read(int value) {} }",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @ParameterizedTest @NullSource public void read(Integer value) {} }"),
                file(1238,
                        "src/test/java/BatchTest.java",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @Test @Timeout(0) public void load() {} }",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @Test @Timeout(3) public void load() {} }"),
                file(1239,
                        "src/test/java/BatchTest.java",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @Test @ParameterizedTest @ValueSource(ints = 1) public void write(int id) {} }",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @ParameterizedTest @ValueSource(ints = 1) public void write(int id) {} }"),
                file(1240,
                        "src/test/java/BatchTest.java",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @TestFactory public String run() { return \"ready\"; } }",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @TestFactory public DynamicTest run() { return DynamicTest.dynamicTest(\"ready\", () -> Assertions.assertTrue(true)); } }"),
                file(1241,
                        "src/test/java/BatchTest.java",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @ParameterizedTest @ValueSource(ints = 2, strings = \"a\") public void load(Object arg) {} }",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @ParameterizedTest @ValueSource(strings = \"a\") public void load(Object arg) {} }"),
                file(1242,
                        "src/test/java/BatchTest.java",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @ParameterizedTest @EmptySource public void save(Integer value) {} }",
                        "import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*; public class BatchTest { @ParameterizedTest @EmptySource public void save(String value) {} }"));
    }
}
