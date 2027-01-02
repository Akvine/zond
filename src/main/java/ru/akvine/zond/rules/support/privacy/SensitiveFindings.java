package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.rules.files.GitIgnore;
import ru.akvine.zond.rules.support.privacy.PersonalData.Category;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Накопитель одного файла. Ни ключи с пользовательским содержимым, ни исходные значения в индекс не попадают. */
public final class SensitiveFindings {
    public enum Group {
        INLINE, SETTING, EMAIL, IDENTIFIER
    }

    public record Finding(Path file, int line, Group group, String label, Confidence confidence,
                          boolean service, boolean example, int additional) {
        public Finding withAdditional(int count) {
            return new Finding(file, line, group, label, confidence, service, example, count);
        }
    }

    public record Bucket(Group group, Confidence confidence, boolean service, boolean example) {
    }

    public record Place(int line, Group group, String label) {
    }

    private static final int LIMIT_PER_GROUP = 64;
    private static final Comparator<Finding> PRIORITY = Comparator.comparing(Finding::confidence)
            .thenComparing(Finding::example)
            .thenComparing(Finding::service)
            .thenComparingInt(Finding::line);
    private static final Pattern SAMPLE = Pattern.compile(
            "(?:^|[./_-])(?:samples?|examples?|fixtures?|template|dummy|mocks?|stubs?)(?:$|[./_-])");
    private static final Pattern ID_HINT = Pattern.compile(
            "(?iu)(?:^|[^\\p{L}\\d_])((?:tele)?phone(?:[ _-]?number)?|tel|mobile(?:[ _-]?number)?|msisdn|"
                    + "card[ _-]?number|pan|cvv2?|cvc2?|ssn|passport(?:[ _-]?number)?|snils|iban|dob|"
                    + "date[ _-]?of[ _-]?birth|birth[ _-]?date|дата рождения|телефон|инн|снилс|паспорт|номер карты)"
                    + "[\"']?\\h{0,8}[:=]\\h{0,8}[\"']?([a-z]{2}\\d{2}[a-z0-9]{11,30}|[+()0-9][0-9()+ ./-]{2,36})");
    private final Map<Bucket, List<Finding>> groups = new LinkedHashMap<>();
    private final Map<Bucket, Integer> overflow = new LinkedHashMap<>();
    private final Set<Place> recorded = new HashSet<>();
    private final Path file;
    private final RedactionDictionary redactions;
    private final boolean fixture;
    private Boolean ignored;

    public SensitiveFindings(Path file) {
        this(file, new RedactionDictionary());
    }

    public SensitiveFindings(Path file, RedactionDictionary redactions) {
        this.redactions = redactions;
        this.file = file;
        String name = file.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        this.fixture = TestPaths.isTest(file) || SAMPLE.matcher(name).find()
                || name.endsWith(".md") || name.endsWith(".rst") || name.endsWith(".mdx") || name.endsWith(".adoc")
                || !name.endsWith(".java") && new ConfigFile(file, List.of()).isNonProduction();
    }

    public void add(int line, Group group, String label, Confidence confidence, boolean service, boolean sample) {
        boolean example = fixture || sample;
        boolean weak = example || service;
        if (!weak && ignored == null) {
            ignored = GitIgnore.around(file).isIgnored(file);
        }
        Confidence adjusted = weak || Boolean.TRUE.equals(ignored) ? Confidence.SUSPICION : confidence;
        Bucket bucket = new Bucket(group, adjusted, service, example);
        List<Finding> list = groups.computeIfAbsent(bucket, unused -> new ArrayList<>());
        Place place = new Place(line, group, label);
        if (list.size() >= LIMIT_PER_GROUP) {
            if (!recorded.contains(place)) {
                overflow.merge(bucket, 1, Integer::sum);
            }
            return;
        }
        if (recorded.add(place)) {
            list.add(new Finding(file, line, group, label, adjusted, service, example, 0));
        }
    }

    /** Оставляем ограниченную выборку для каждого варианта фильтра до применения настроек правил. */
    public void collect(List<Finding> result) {
        groups.forEach((bucket, findings) -> {
            int omitted = overflow.getOrDefault(bucket, 0);
            if (omitted > 0) {
                findings.set(findings.size() - 1, findings.getLast().withAdditional(omitted));
            }
            result.addAll(findings);
        });
    }

    public static List<Finding> select(List<Finding> all, Group group, boolean examples, boolean service) {
        List<Finding> selected = new ArrayList<>();
        List<Finding> current = new ArrayList<>();
        for (Finding finding : all) {
            if (finding.group() != group || finding.example() && !examples || finding.service() && !service) {
                continue;
            }
            if (!current.isEmpty() && !current.getFirst().file().equals(finding.file())) {
                appendFile(current, selected);
                current.clear();
            }
            current.add(finding);
        }
        appendFile(current, selected);
        return selected;
    }

    public static void appendFile(List<Finding> current, List<Finding> selected) {
        if (current.size() <= LIMIT_PER_GROUP) {
            selected.addAll(current);
            return;
        }
        current.sort(PRIORITY);
        int omitted = current.size() - LIMIT_PER_GROUP;
        for (int i = 0; i < current.size(); i++) {
            Finding item = current.get(i);
            omitted += item.additional();
            if (i < LIMIT_PER_GROUP) {
                selected.add(item.additional() == 0 ? item : item.withAdditional(0));
            }
        }
        selected.set(selected.size() - 1, selected.getLast().withAdditional(omitted));
    }

    public void value(int line, String key, String raw, boolean checkKey, boolean sample) {
        String text = CredentialValues.unquote(raw.strip());
        if (text.isEmpty()) {
            return;
        }
        boolean inline = content(line, text, sample, true);
        if (!inline && checkKey) {
            CredentialValues.Kind kind = CredentialValues.forSetting(key, text);
            if (kind != CredentialValues.Kind.ABSENT) {
                redactions.credential(text);
                String label = kind == CredentialValues.Kind.FALLBACK
                        ? "запасное значение для секретной настройки" : "литерал в поле учётных данных";
                Confidence confidence = kind == CredentialValues.Kind.DEFAULT ? Confidence.SUSPICION : Confidence.PROBABLE;
                add(line, Group.SETTING, label, confidence, false, sample);
            }
        }
        if (!key.isBlank() && text.length() <= 48 && text.chars().anyMatch(Character::isDigit)) {
            identifier(line, PersonalData.named(key), text, sample);
        }
    }

    public boolean content(int line, String text, boolean sample, boolean checkEmbedded) {
        return content(line, text, sample, checkEmbedded, true);
    }

    public boolean content(int line, String text, boolean sample, boolean checkEmbedded, boolean assignments) {
        PersonalData.addresses(text, address -> {
            if (!address.example() && !PersonalData.userInfo(text, address)) {
                Category category = address.service() ? Category.SERVICE_EMAIL : Category.EMAIL;
                add(line, Group.EMAIL, category.label(), Confidence.PROBABLE, address.service(), sample);
            }
        });
        identifiers(text, type -> add(line, Group.IDENTIFIER, type.label(), Confidence.PROBABLE, false, sample));
        if (!checkEmbedded) {
            return false;
        }
        boolean[] found = {false};
        Consumer<InlineCredentials.Match> record = match -> {
            redactions.remember(text.substring(match.start(), match.end()));
            if (InlineCredentials.clippedExample(text, match)) {
                return;
            }
            if (!found[0]) {
                Confidence confidence = switch (match.type()) {
                    case PRIVATE_KEY, USER_INFO, PARAMETER -> Confidence.CONFIRMED;
                    case TOKEN, HEADER, ASSIGNMENT, COOKIE, COMMAND -> Confidence.PROBABLE;
                };
                add(line, Group.INLINE, match.type().label(), confidence, false, sample);
                found[0] = true;
            }
        };
        InlineCredentials.formats(text, record);
        if (assignments) {
            InlineAssignments.scan(text, record);
        }
        return found[0];
    }

    public static void identifiers(String text, Consumer<Category> matched) {
        if ((text.indexOf(':') >= 0 || text.indexOf('=') >= 0) && text.length() <= 65_536) {
            Matcher hint = ID_HINT.matcher(text);
            while (hint.find()) {
                Category category = PersonalData.named(hint.group(1));
                if (PersonalData.literal(category, hint.group(2).strip())) {
                    matched.accept(category);
                }
            }
        }
    }

    public void identifier(int line, Category type, String value, boolean sample) {
        if (PersonalData.literal(type, value)) {
            redactions.remember(value);
            add(line, Group.IDENTIFIER, type.label(), Confidence.PROBABLE, false, sample);
        }
    }
}
