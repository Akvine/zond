package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

import static ru.akvine.zond.rules.GenericRenderingPrecisionTest.CONTACT;
import static ru.akvine.zond.rules.GenericRenderingPrecisionTest.SECRET;

public class EncodingDisclosurePrecisionTest {
    private static final String HEADER = """
            import org.slf4j.Logger;
            import tools.jackson.databind.ObjectMapper;
            import com.google.gson.Gson;
            import java.util.*;
            import java.net.*;
            import java.nio.*;
            import java.nio.charset.*;
            import java.util.Base64.Encoder;
            import static java.nio.charset.StandardCharsets.UTF_8;
            public class DisclosureProbe {
                public static final Base64.Encoder writer = Base64.getMimeEncoder();
                public static String mask(String raw) { return "***"; }
                public static String convert(Encoder encoder, String input) {
                    return new String(encoder.encode(input.getBytes(UTF_8)), UTF_8);
                }
                public static void run(Logger log, ObjectMapper mapper, Gson codec, String password, String email) {
                    Encoder local = Base64.getUrlEncoder();
                    Base64.Encoder alias = local;
                    Base64.Decoder reader = Base64.getDecoder();
                    Charset charset = UTF_8;
                    HexFormat hex = HexFormat.of();
            """;

    public static boolean visible(String message, String marker) {
        byte[] bytes = marker.getBytes(StandardCharsets.UTF_8);
        return message.contains(marker) || message.contains(HexFormat.of().formatHex(bytes))
                || message.replace("\\u003d", "=").contains(Base64.getEncoder().encodeToString(bytes));
    }

    public static void verify(Path temp, String source) throws Exception {
        List<ILoggingEvent> events = RuntimeLogProbe.execute(temp, source, (type, logger) ->
                type.getMethod("run", org.slf4j.Logger.class, ObjectMapper.class, Gson.class, String.class, String.class)
                        .invoke(null, logger, new ObjectMapper(), new Gson(), SECRET, CONTACT),
                true, ObjectMapper.class, JsonFactory.class, JsonIgnore.class, Gson.class);
        GenericRenderingPrecisionTest.compare(source, events, EncodingDisclosurePrecisionTest::visible);
    }

    @Test
    public void reversibleEncodingPreservesSourceAndMasking(@TempDir Path temp) throws Exception {
        StringBuilder text = new StringBuilder(HEADER);
        int index = 0;
        for (String expression : List.of(
                "new String(writer.encode(SRC.getBytes(UTF_8)), UTF_8)",
                "new String(local.encode(SRC.getBytes(UTF_8)), UTF_8)",
                "new String(alias.encode(SRC.getBytes(UTF_8)), UTF_8)",
                "convert(local, SRC)", "writer.encodeToString(SRC.getBytes(UTF_8))",
                "new String(reader.decode(writer.encodeToString(SRC.getBytes(UTF_8))), UTF_8)",
                "new String(hex.parseHex(hex.formatHex(SRC.getBytes(UTF_8))), UTF_8)",
                "URLDecoder.decode(URLEncoder.encode(SRC, UTF_8), UTF_8)",
                "new String(charset.encode(SRC).array(), UTF_8)",
                "new String(writer.encode(ByteBuffer.wrap(SRC.getBytes(UTF_8))).array(), UTF_8)",
                "UTF_8.decode(ByteBuffer.wrap(SRC.getBytes(UTF_8))).toString()",
                "CharBuffer.wrap(SRC).toString()")) {
            for (String input : List.of("password", "mask(password)", "email", "mask(email)")) {
                String name = "out" + index++;
                String value = expression.replace("SRC", input);
                text.append("        String ").append(name).append(" = ").append(value).append(";\n");
                for (String argument : List.of(value, name, "List.of(" + name + ")",
                        "codec.toJson(List.of(" + name + "))", "mapper.writeValueAsString(List.of(" + name + "))")) {
                    text.append("        log.info(\"{}\", ").append(argument).append(");\n");
                }
            }
        }
        verify(temp, text.append("    }\n}\n").toString());
    }

    @Test
    public void byteCountAndBufferMetadataAreIndependentOfPayload(@TempDir Path temp) throws Exception {
        verify(temp, HEADER + """
                        ByteBuffer raw = ByteBuffer.wrap(password.getBytes(UTF_8));
                        ByteBuffer encoded = charset.encode(email);
                        log.info("{}", raw);
                        log.info("{}", encoded);
                        log.info("{}", writer.encode(ByteBuffer.wrap(password.getBytes(UTF_8))));
                        log.info("{}", writer.encode(password.getBytes(UTF_8), new byte[128]));
                        log.info("{}", reader.decode(writer.encode(email.getBytes(UTF_8)), new byte[128]));
                        log.info("{}", writer.encode(password.getBytes(UTF_8)).length);
                        log.info("{}", new String(raw.array(), UTF_8));
                        log.info("{}", new String(encoded.array(), UTF_8));
                        log.info("{}", mapper.writeValueAsString(raw));
                        log.info("{}", mapper.writeValueAsString(encoded));
                    }
                }
                """);
    }
}
