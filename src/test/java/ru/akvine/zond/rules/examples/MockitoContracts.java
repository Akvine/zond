package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;

public final class MockitoContracts {
    private MockitoContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(1243,
                        "src/test/java/GatewayTest.java",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = spy(new Gateway()); when(gateway.read(\"x\", 2)).thenReturn(\"item\"); } }",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = spy(new Gateway()); doReturn(\"item\").when(gateway).read(\"x\", 2); } }"),
                file(1244,
                        "src/test/java/GatewayTest.java",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); when(gateway.read(anyString(), 2)).thenReturn(\"row\"); } }",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); when(gateway.read(anyString(), eq(2))).thenReturn(\"row\"); } }"),
                file(1245,
                        "src/test/java/GatewayTest.java",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class); gateway.save(\"item\"); String value = captor.getValue(); } }",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class); gateway.save(\"item\"); verify(gateway).save(captor.capture()); String value = captor.getValue(); } }"),
                file(1246,
                        "src/test/java/GatewayTest.java",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); gateway.read(\"row\", 1); verify(gateway).read(anyString(), any()); } }",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); gateway.read(\"row\", 1); verify(gateway).read(anyString(), anyInt()); } }"),
                file(1247,
                        "src/test/java/GatewayTest.java",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); verify(gateway, times(-1)).save(\"order\"); } }",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); verify(gateway, times(0)).save(\"order\"); } }"),
                file(1248,
                        "src/test/java/GatewayTest.java",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); doReturn(100).when(gateway).read(\"order\", 1); } }",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); doReturn(\"saved\").when(gateway).read(\"order\", 1); } }"),
                file(1249,
                        "src/test/java/GatewayTest.java",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); when(gateway.read(\"order\", 1)).thenThrow(new IOException()); } }",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); when(gateway.read(\"order\", 1)).thenThrow(new IllegalStateException()); } }"),
                file(1250,
                        "src/test/java/GatewayTest.java",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); when(gateway.read(\"order\", 1)); } }",
                        "import java.io.*; import org.mockito.*; import static org.mockito.Mockito.*; public class GatewayTest { public static class Gateway { public String read(String key, int index) { return key.substring(index); } public void save(String value) {} } @org.junit.jupiter.api.Test public void setup() { Gateway gateway = mock(Gateway.class); when(gateway.read(\"order\", 1)).thenReturn(\"saved\"); } }"));
    }
}
