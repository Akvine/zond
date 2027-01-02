package ru.akvine.zond.rules.quality;

import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.TestRuleCatalog;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Разметка относится к конкретному файлу и группе взаимозаменяемых правил. Внешние примеры никогда не запускаются. */
public record AccuracyCorpus(Path source, List<Case> cases, String digest) {
    public static final String HEADER = "id\tfamily\tfile\trules\tpositive\tcounters";
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9._-]+");
    private static final Pattern RULE = Pattern.compile("jr:[0-9]+");

    public record Case(String id, String family, Path file, Set<String> rules, boolean positive, String counters) {
        public Case {
            rules = Set.copyOf(rules);
        }

        public boolean matches(Violation finding) {
            if (!file.equals(finding.file().toAbsolutePath().normalize())) {
                return false;
            }
            return rules.contains(finding.ruleCode()) || finding.evidence().relatedRules().stream().anyMatch(rules::contains);
        }
    }

    public AccuracyCorpus {
        cases = List.copyOf(cases);
    }

    public static AccuracyCorpus load(Path folder) throws IOException {
        Path source = folder.resolve("source").toRealPath();
        Path labels = folder.resolve("cases.tsv");
        List<String> rows = Files.readAllLines(labels);
        if (rows.size() < 2 || !HEADER.equals(rows.getFirst())) {
            throw new IllegalArgumentException("Отсутствуют разметка или заголовок cases.tsv");
        }
        Set<String> ids = new HashSet<>();
        Map<Path, Set<String>> sites = new LinkedHashMap<>();
        List<Case> cases = new ArrayList<>();
        for (int i = 1; i < rows.size(); i++) {
            String[] parts = rows.get(i).split("\t", -1);
            if (parts.length != 6 || !NAME.matcher(parts[0]).matches() || !NAME.matcher(parts[1]).matches()
                    || !ids.add(parts[0]) || !Set.of("0", "1").contains(parts[4])) {
                throw new IllegalArgumentException("Неверная или повторная запись cases.tsv, строка " + (i + 1));
            }
            Path file = source.resolve(parts[2]).normalize();
            if (!file.startsWith(source) || !Files.isRegularFile(file) || !file.toRealPath().equals(file)) {
                throw new IllegalArgumentException("Недоступный файл в выборке, строка " + (i + 1));
            }
            Set<String> rules = Set.of(parts[3].split(",", -1));
            Set<String> previous = sites.computeIfAbsent(file, ignored -> new HashSet<>());
            for (String code : rules) {
                if (!RULE.matcher(code).matches() || !previous.add(code)) {
                    throw new IllegalArgumentException("Повторная или неизвестная метка правила, строка " + (i + 1));
                }
            }
            cases.add(new Case(parts[0], parts[1], file, rules, parts[4].equals("1"), parts[5]));
        }
        return new AccuracyCorpus(source, cases, digest(source, labels));
    }

    public static String digest(Path source, Path labels) throws IOException {
        MessageDigest digest = sha256();
        add(digest, "cases.tsv", labels);
        try (java.util.stream.Stream<Path> paths = Files.walk(source)) {
            for (Path path : paths.sorted().toList()) {
                if (Files.isSymbolicLink(path)) {
                    throw new IllegalArgumentException("Ссылки на внешние данные в выборке недопустимы");
                }
                if (Files.isRegularFile(path)) {
                    add(digest, source.relativize(path).toString().replace('\\', '/'), path);
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    public static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    public static void add(MessageDigest digest, String name, Path file) throws IOException {
        digest.update(name.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        MessageDigest content = sha256();
        byte[] buffer = new byte[8192];
        try (InputStream stream = Files.newInputStream(file)) {
            int length;
            while ((length = stream.read(buffer)) != -1) {
                content.update(buffer, 0, length);
            }
        }
        digest.update(content.digest());
    }

    public List<Rule> rules() throws ReflectiveOperationException {
        Set<String> codes = new TreeSet<>();
        cases.forEach(test -> codes.addAll(test.rules()));
        List<Rule> result = new ArrayList<>();
        for (Rule rule : TestRuleCatalog.load()) {
            if (codes.remove(rule.code())) {
                result.add(rule);
            }
        }
        if (!codes.isEmpty()) {
            throw new IllegalArgumentException("Неизвестные правила " + codes);
        }
        return result;
    }

    public Map<String, Boolean> observed(List<Violation> findings) {
        Map<Path, List<Violation>> byPath = new LinkedHashMap<>();
        for (Violation finding : findings) {
            byPath.computeIfAbsent(finding.file().toAbsolutePath().normalize(), ignored -> new ArrayList<>()).add(finding);
        }
        Map<String, Boolean> result = new LinkedHashMap<>();
        for (Case test : cases) {
            result.put(test.id(), byPath.getOrDefault(test.file(), List.of()).stream().anyMatch(test::matches));
        }
        return result;
    }
}
