package ru.akvine.zond.services;

import static ru.akvine.zond.models.MethodStore.hash;

import com.github.javaparser.ast.body.CallableDeclaration;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.Map.Entry;
import ru.akvine.zond.models.*;
import ru.akvine.zond.models.ScanInsights.Detail;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.support.privacy.PrivateText;

/** Сравниваем только сопоставимые снимки. Сдвиг строк выше метода не меняет идентификатор. */
final class FindingsReview {
    private static final String PREFIX = "ZOND-BASELINE-1 ";
    private static final Map<String, String> FIXES = Map.ofEntries(
            Map.entry("jr:2", "Вынесите вызываемый метод в отдельный бин и вызывайте через внедрённую зависимость."),
            Map.entry("jr:328", "Обработайте нулевой делитель до вычисления выражения."),
            Map.entry("jr:329", "Проверьте обе границы индекса перед доступом к элементу."),
            Map.entry("jr:330", "Обработайте отсутствие значения через orElseGet или явную проверку."),
            Map.entry("jr:633", "Используйте управляемый экземпляр, который вернул merge()."),
            Map.entry("jr:634", "Загрузите нужную связь в транзакции и передайте наружу DTO."),
            Map.entry("jr:635", "Дождитесь окончания записи или защитите обе операции общей блокировкой."),
            Map.entry(
                    "jr:636",
                    "Для счётчика используйте incrementAndGet(), для составного изменения — общую блокировку."),
            Map.entry("jr:637", "Публикуйте данные до установки volatile-флага или передайте результат через Future."),
            Map.entry("jr:638", "Укажите подходящий режим округления или обработайте ArithmeticException."),
            Map.entry("jr:639", "Проверьте порядок границ до создания интервала."),
            Map.entry("jr:640", "Передайте контекст через contextWrite ниже операции чтения."),
            Map.entry("jr:641", "Подтвердите сообщение после успешной обработки и сохраняйте ключ идемпотентности."),
            Map.entry("jr:642", "Замените вложенное ожидание продолжением или верните Future вызывающему коду."),
            Map.entry("jr:643", "Проверьте границы транзакции и предусмотрите компенсацию независимой записи."),
            Map.entry("jr:644", "Завершайте цепочку событий при повторном получении уже обработанного события."),
            Map.entry("jr:645", "Проверяйте идентификатор сообщения и сохраняйте результат обработки атомарно."),
            Map.entry(
                    "jr:646", "Передайте зависимость в конструктор или перенесите её использование в @PostConstruct."),
            Map.entry(
                    "jr:647",
                    "Если нужна отдельная транзакция на каждую попытку, поместите retry снаружи транзакционного аспекта."),
            Map.entry("jr:648", "Разорвите цепочку подстановок, задав одно из свойств явно."),
            Map.entry(
                    "jr:649",
                    "Сопоставьте каждое начало транзакции с одним завершением и проверяйте её состояние при обработке ошибки."),
            Map.entry(
                    "jr:650",
                    "Если изменения нужно сохранить, синхронизируйте контекст с БД до отсоединения сущности."),
            Map.entry(
                    "jr:651",
                    "Перед запросом, который зависит от изменений, выполните flush или выберите подходящий режим синхронизации."),
            Map.entry("jr:652", "Сверьте имена колонок с миграциями целевого модуля."),
            Map.entry("jr:653", "Согласуйте запрос с версией миграции, развёрнутой в целевой среде."),
            Map.entry(
                    "jr:654",
                    "Запрашивайте положительное число элементов. Для прекращения подписки используйте cancel()."),
            Map.entry(
                    "jr:655",
                    "Предусмотрите компенсацию внешнего действия или перенесите отправку в transactional outbox."),
            Map.entry(
                    "jr:656",
                    "Подтверждайте обработанное смещение после успешной записи и учитывайте повторную доставку."),
            Map.entry("jr:657", "Обновляйте кеш только после успешного коммита."),
            Map.entry("jr:658", "Согласуйте HTTP-метод и обязательные параметры запроса клиента и обработчика."),
            Map.entry("jr:659", "Проверьте имена свойств по всей цепочке от исходного типа до целевого."),
            Map.entry("jr:660", "Проверьте границы аргументов с учётом допустимых значений метода."),
            Map.entry(
                    "jr:661",
                    "Соблюдайте единый порядок захвата и освобождайте блокировку перед ожиданием зависимой задачи."),
            Map.entry(
                    "jr:662", "Восстановите прежнее значение или вызовите remove() в finally перед выходом из задачи."),
            Map.entry("jr:663", "Дождитесь join() и проверьте успешное завершение подзадачи."),
            Map.entry(
                    "jr:664",
                    "Обработайте результат CAS. Если нужна повторная попытка, пересчитайте значение после нового чтения."),
            Map.entry(
                    "jr:665",
                    "Используйте putIfAbsent, compute или условную замену в зависимости от требуемой операции."),
            Map.entry(
                    "jr:666",
                    "Если важны промежуточные изменения, сравнивайте ссылку вместе с версией, например через AtomicStampedReference."));

    public static ScanInsights build(
            ScanContext context,
            List<Violation> issues,
            AnalysisRun run,
            boolean enabled,
            String baseline,
            String save,
            List<Rule> rules,
            ScanOptions options,
            boolean parsed,
            String settings) {
        List<String> coverage = run.coverage().summary().stream().map(PrivateText::mask).toList();
        if (!enabled && baseline.isBlank() && save.isBlank()) {
            return coverage.isEmpty() ? ScanInsights.EMPTY : new ScanInsights(coverage, Map.of(), List.of(), true);
        }
        ArrayList<String> summary = new ArrayList<>(coverage);
        if (enabled) {
            summary.addAll(run.coverage().dependencyDetails());
            summary.addAll(run.summary());
            if (run.store.enabled()) {
                summary.add("Повторно использовано сводок · " + run.store.hits());
            }
            if (run.store.syntaxHits() > 0) {
                summary.add("Повторно использовано проверок синтаксиса · " + run.store.syntaxHits());
            }
            if (run.store.failed()) {
                summary.add("Постоянный кэш недоступен. Использован обычный анализ.");
            }
        }
        String profile = PREFIX
                + hash(rules.stream()
                                .map(r -> r.code() + r.description())
                                .sorted()
                                .toList()
                        + "|" + options.minLevel() + "|" + options.minConfidence() + "|" + options.skipTests()
                        + "|" + options.testRulesOnly() + "|"
                        + options.exclusions().patterns()
                        + "|" + new TreeSet<>(options.skippedKinds()) + "|" + settings);
        boolean full = !options.changedOnly() && parsed;
        Set<String> old = null;
        if (!baseline.isBlank()) {
            List<String> lines = read(Path.of(baseline));
            if (lines.isEmpty()
                    || !profile.equals(lines.getFirst())
                    || lines.stream().skip(1).anyMatch(s -> !s.matches("[a-f0-9]{64} [^ ]+ .+"))) {
                summary.add("Снимок недоступен или отличается набор проверок. Сравнение пропущено.");
            } else {
                old = new TreeSet<>(lines.subList(1, lines.size()));
            }
        }
        Map<Path, SourceFile> sources = new HashMap<>();
        context.sources().forEach(s -> sources.put(s.path(), s));
        Map<String, Integer> groups = new HashMap<>(), occurrences = new HashMap<>();
        issues.forEach(v -> groups.merge(run.cause(v), 1, Integer::sum));
        IdentityHashMap<Violation, Detail> details = new IdentityHashMap<Violation, ScanInsights.Detail>();
        List<String> snapshot = new ArrayList<>();
        snapshot.add(profile);
        int added = 0;
        Path current = null;
        List<String> lines = List.of();
        NavigableMap<Integer, CallableDeclaration<?>> methods = new TreeMap<>();
        for (Violation v : issues) {
            if (!v.file().equals(current)) {
                current = v.file();
                lines = Files.isRegularFile(current) ? read(current) : List.of();
                methods.clear();
                SourceFile file = sources.get(current);
                if (file != null) {
                    for (CallableDeclaration<?> m : file.nodesOf(CallableDeclaration.class)) {
                        m.getBegin().ifPresent(pos -> methods.put(pos.line, m));
                    }
                }
            }
            Entry<Integer, CallableDeclaration<?>> entry = methods.floorEntry(v.line());
            String owner = entry != null
                            && entry.getValue()
                                    .getEnd()
                                    .filter(p -> p.line >= v.line())
                                    .isPresent()
                    ? entry.getValue().getSignature().asString()
                    : "";
            String line = v.line() > 0 && v.line() <= lines.size()
                    ? lines.get(v.line() - 1).strip()
                    : v.message();
            String file = relative(context.root(), v.file());
            String basis = hash(v.ruleCode() + "\n" + file + "\n" + owner + "\n" + line);
            String id = hash(basis + ":" + occurrences.merge(basis, 1, Integer::sum));
            snapshot.add(id + " " + v.ruleCode() + " " + PrivateText.mask(file));
            String state = "";
            if (old != null) {
                if (old.remove(snapshot.getLast())) {
                    state = "unchanged";
                } else {
                    state = "new";
                    added++;
                }
            }
            String cause = run.cause(v);
            String group = enabled && !cause.isEmpty() && groups.get(cause) > 1
                    ? hash(cause).substring(0, 10)
                    : "";
            details.put(
                    v,
                    new ScanInsights.Detail(
                            id,
                            state,
                            group,
                            enabled ? reason(v) : "",
                            enabled ? FIXES.getOrDefault(v.ruleCode(), "") : ""));
        }
        if (enabled) {
            long grouped = groups.entrySet().stream()
                    .filter(e -> !e.getKey().isEmpty() && e.getValue() > 1)
                    .count();
            if (grouped > 0) {
                summary.add("Общих источников нескольких находок · " + grouped);
            }
        }
        if (old != null) {
            summary.add("Новых · " + added + ", известных · " + (issues.size() - added)
                    + (full ? ", исчезнувших · " + old.size() : ". Неполная проверка, исчезнувшие не определялись."));
            if (full) {
                old.stream().limit(10).forEach(s -> summary.add("Исчезла · " + s.substring(65)));
            }
        }
        if (!save.isBlank()) {
            if (!full) {
                summary.add("Неполная проверка. Снимок не обновлён.");
            } else {
                write(Path.of(save), snapshot);
            }
        }
        return new ScanInsights(
                summary.stream().map(PrivateText::mask).toList(),
                Collections.unmodifiableMap(details),
                old != null && full ? List.copyOf(old) : List.of(),
                !parsed);
    }

    private static String reason(Violation issue) {
        if (!issue.evidence().explanation().isEmpty()) {
            return issue.evidence().explanation();
        }
        return switch (issue.confidenceOrDefault()) {
            case CONFIRMED -> issue.message().contains("SMT")
                    ? "Условие проверено решателем на выбранном пути."
                    : "Проверка установила нарушение по доступным фактам.";
            case PROBABLE -> switch (issue.ruleCode()) {
                case "jr:634" -> "Фактический план загрузки ORM может отличаться.";
                case "jr:635",
                        "jr:636",
                        "jr:637" -> "Порядок обращений зависит от планировщика и внешней синхронизации.";
                default -> "Вывод зависит от условий выполнения, которые нельзя полностью установить по исходникам.";
            };
            case SUSPICION -> "Для подтверждения нужны сведения о достижимости или настройках приложения.";
        };
    }

    private static String relative(Path root, Path file) {
        Path path = root.toAbsolutePath().normalize();
        if (Files.isRegularFile(path)) {
            path = path.getParent();
        }
        return path.relativize(file.toAbsolutePath().normalize())
                .toString()
                .replace('\\', '/')
                .replaceAll("[\\r\\n]", "_");
    }

    private static List<String> read(Path file) {
        try {
            return Files.readAllLines(file);
        } catch (IOException e) {
            return List.of();
        }
    }

    private static void write(Path file, List<String> snapshot) {
        try {
            if (Files.exists(file)
                    && (Files.isSymbolicLink(file)
                            || !read(file).stream().findFirst().orElse("").startsWith(PREFIX))) {
                throw new IOException("Файл не является снимком Zond");
            }
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = Files.createTempFile(file.toAbsolutePath().getParent(), "snapshot-", ".tmp");
            try {
                Files.write(tmp, snapshot);
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось записать снимок " + file, e);
        }
    }
}
