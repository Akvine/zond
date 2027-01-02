package ru.akvine.zond.rules.support;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.DuplicateKey;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.JsonDocument;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.SqlStatements;

import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/** Импорт локальных измерений. Пути из JSON служат ключами и никогда не используются для чтения файлов. */
public final class ObservedQueryPlans {
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");
    private final Map<Key, Observation> plans = new HashMap<>();

    public record Key(Path file, String fingerprint, int line) {
    }

    public record Observation(FindingEvidence.Origin source, List<String> reasons) {
    }

    public void match(ScanContext context, BiConsumer<SqlSources.Query, Observation> report) {
        for (TextFile file : context.textFiles()) {
            if (file.type() == TextFileType.QUERY_PLAN && !TestPaths.isTest(file.path())) {
                load(file);
            }
        }
        if (plans.isEmpty()) {
            return;
        }
        for (SqlSources.Query query : SqlSources.of(context)) {
            if (query.nativeSql()) {
                match(query, report);
            }
        }
        for (TextFile file : context.textFiles()) {
            if (file.type() == TextFileType.SQL && !TestPaths.isTest(file.path())) {
                for (SqlStatements.Statement statement : SqlStatements.withLines(file.lines(), null)) {
                    match(new SqlSources.Query(file.path(), statement.line(), statement.text(), Optional.empty(), true), report);
                }
            }
        }
    }

    public void load(TextFile plan) {
        List<DuplicateKey> duplicates = new ArrayList<>();
        Optional<YamlNode> parsed = JsonDocument.parse(plan.lines(), duplicates);
        if (!duplicates.isEmpty() || parsed.isEmpty() || !parsed.get().get("zondQueryPlans").is("postgresql/1")) {
            return;
        }
        Path base = plan.path().toAbsolutePath().normalize().getParent();
        PostgresTableStats tables = new PostgresTableStats(parsed.get().get("tables"));
        for (YamlNode row : parsed.get().get("queries").items()) {
            String name = row.get("file").text();
            String digest = row.get("sha256").text().toLowerCase(Locale.ROOT);
            double line = row.get("line").exists() ? PostgresMeasurement.number(row, "line") : 0;
            if (name.isBlank() || !DIGEST.matcher(digest).matches() || line < 0 || line != (int) line) {
                continue;
            }
            try {
                Path target = Path.of(name.replace('\\', '/'));
                Path file = base.resolve(target).normalize();
                if (target.getRoot() != null || target.normalize().startsWith("..") || !file.startsWith(base)) {
                    continue;
                }
                List<String> reasons = PostgresMeasurement.reasons(row, tables);
                if (!reasons.isEmpty()) {
                    FindingEvidence.Origin origin = new FindingEvidence.Origin(plan.path(), row.line());
                    plans.putIfAbsent(new Key(file, digest, (int) line), new Observation(origin, reasons));
                }
            } catch (InvalidPathException ignored) {
                // Независимые измерения в этом же документе по-прежнему пригодны.
            }
        }
    }

    public void match(SqlSources.Query query, BiConsumer<SqlSources.Query, Observation> report) {
        String digest = fingerprint(query.text());
        Path file = query.file().toAbsolutePath().normalize();
        Observation observation = plans.get(new Key(file, digest, query.line()));
        if (observation == null) {
            observation = plans.get(new Key(file, digest, 0));
        }
        if (observation != null) {
            report.accept(query, observation);
        }
    }

    /** Сохраняем пробелы в строковых литералах и регистр идентификаторов. */
    public static String fingerprint(String sql) {
        String text = sql.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (text.endsWith(";")) {
            text = text.substring(0, text.length() - 1).stripTrailing();
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }
}
