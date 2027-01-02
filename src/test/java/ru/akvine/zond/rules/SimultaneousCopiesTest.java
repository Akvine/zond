package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.SimultaneousCopiesRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class SimultaneousCopiesTest {
    private static final String METHOD = """
            import java.io.*;
            import java.nio.file.*;
            import java.util.*;
            import org.springframework.web.multipart.MultipartFile;
            class Store {
                Object send(InputStream stream, Path path, MultipartFile upload, Path other) throws Exception {
                    %s
                }
            }
            """;

    public List<Violation> scan(String body) {
        return RuleTests.check(new SimultaneousCopiesRule(), METHOD.formatted(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "byte[] bytes=stream.readAllBytes(); return payload(bytes, bytes.clone());",
            "byte[] bytes=stream.readAllBytes(); return payload(bytes.clone(), bytes);",
            "byte[] bytes=Files.readAllBytes(path); byte[] alias=bytes; return payload(alias, Arrays.copyOf(bytes,alias.length));",
            "byte[] data=upload.getBytes(); byte[] copy=data.clone(); sendToCache(copy); return data;",
            "byte[] data=upload.getInputStream().readAllBytes(); return new Pair(data, data.clone());",
            "byte[] data=stream.readAllBytes(); return new Object[]{ data, data.clone() };",
            "ByteArrayOutputStream out=new ByteArrayOutputStream(); stream.transferTo(out); byte[] b=out.toByteArray(); send(out); return b;",
            "if(Files.size(other)>256){return null;} byte[] b=Files.readAllBytes(path); return payload(b,b.clone());",
            "byte[] b=Files.readAllBytes(path); if(b.length<5000000){return null;} return payload(b,b.clone());"
    })
    public void findsLiveCopiesAndTracksTheExactInput(String body) {
        assertThat(scan(body)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("2 × N байт");
            assertThat(issue.evidence().origins()).hasSize(2);
        });
    }

    @Test
    public void reportsThePeakOnceForEachOrigin() {
        String body = """
                byte[] original=stream.readAllBytes();
                String encoded=Base64.getEncoder().encodeToString(original);
                byte[] encryptedCopy=original.clone();
                send(original, encoded, encryptedCopy);
                byte[] uploadBytes=upload.getBytes();
                return payload(uploadBytes, HexFormat.of().formatHex(uploadBytes));
                """;
        List<Violation> results = scan(body);
        assertThat(results).extracting(Violation::line).containsExactly(9,12);
        assertThat(results.getFirst().message()).contains("10/3 × N");
        assertThat(results.getLast().message()).contains("3 × N");
    }

    @Test
    public void countsReferencesRatherThanDeepCopiesOfRows() {
        assertThat(scan("List<String> rows=Files.readAllLines(path); return pair(rows, new ArrayList<>(rows));"))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("2 × N ссылок"));
        String dao = """
                interface Items extends JpaRepository<Order, Long> {}
                class Store {
                    Object select(Items items) {
                        List<Order> rows=items.findAll();
                        return payload(rows, rows.toArray());
                    }
                }
                """;
        assertThat(RuleTests.check(new SimultaneousCopiesRule(), dao)).hasSize(1);
        assertThat(RuleTests.check(new SimultaneousCopiesRule(), dao.replace("findAll()", "findTop30ById()"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "byte[] b=stream.readAllBytes(); return b.clone();",
            "byte[] b=stream.readAllBytes(); byte[] alias=b; return payload(b,alias);",
            "byte[] b=stream.readAllBytes(); send(b); byte[] copy=b.clone(); return copy;",
            "byte[] b=stream.readAllBytes(); byte[] copy=b.clone(); b=null; return copy;",
            "byte[] b=stream.readAllBytes(); return payload(b,Arrays.copyOf(b,10));",
            "byte[] b=stream.readNBytes(1024); return payload(b,b.clone());",
            "byte[] b=stream.readAllBytes(); if(b.length>1024){return null;} return payload(b,b.clone());",
            "if(upload.getSize()>1024L*1024){throw new IOException();} byte[] b=upload.getBytes(); return payload(b,b.clone());",
            "if(1024<Files.size(path)){return null;} byte[] b=Files.readAllBytes(path); return payload(b,b.clone());",
            "List<String> rows=Files.readAllLines(path); if(rows.size()>50){return null;} return payload(rows, rows.toArray());",
            "byte[] b=stream.readAllBytes(); byte[] otherBytes=upload.getBytes(); return payload(b, otherBytes);",
            "byte[] b=stream.readAllBytes(); if(other!=null){return b.clone();}return b;",
            "ByteArrayOutputStream out=new ByteArrayOutputStream(); stream.transferTo(out); out.reset(); return pair(out,out.toByteArray());",
            "ByteArrayOutputStream out=new ByteArrayOutputStream(); stream.transferTo(out); byte[] b=out.toByteArray(); out.reset(); return b;",
            "byte[] b=new ByteArrayInputStream(new byte[15]).readAllBytes(); return payload(b,b.clone());"
    })
    public void skipsBoundedDataAliasesAndNonoverlappingUses(String body) {
        assertThat(scan(body)).isEmpty();
    }

    @Test
    public void ignoresHomonymousFileApis() {
        String code = """
                class Files { static byte[] readAllBytes(Path p){return null;} }
                class Store {
                    Object f(Path p) {
                        byte[] b=Files.readAllBytes(p);
                        return pair(b,b.clone());
                    }
                }
                """;
        assertThat(RuleTests.check(new SimultaneousCopiesRule(), code)).isEmpty();
    }
}
