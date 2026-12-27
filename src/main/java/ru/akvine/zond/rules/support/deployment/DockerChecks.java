package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.Dockerfiles.Instruction;
import ru.akvine.zond.rules.files.Dockerfiles.Stage;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.OrderedCycles;
import ru.akvine.zond.rules.support.Review;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Общая проверка управляющих инструкций и ссылок между этапами Dockerfile. */
public final class DockerChecks {
    public enum Kind {
        LITERAL, SHADOWED, IGNORED, ALIAS, CYCLE, UNDEFINED, DEPENDENCIES, PACKAGES, DELETED
    }

    private static final Set<String> SINGLETON = Set.of("ENTRYPOINT", "CMD", "HEALTHCHECK");
    private static final Set<String> RESERVED = Set.of("scratch", "context");
    private static final Pattern COPY_FROM = Pattern.compile("^--from=(\\S+)$", Pattern.CASE_INSENSITIVE);
    private final FileFindings<Kind> findings = new FileFindings<>(Kind.class);

    private DockerChecks(ScanContext context) {
        for (DockerBuild build : DockerBuild.of(context).values()) {
            stages(build);
            instructions(build);
        }
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        if (kind == Kind.LITERAL) {
            for (ContainerDeployments.Site site : ContainerDeployments.of(context).literal()) {
                scan.report(site.path(), site.line(), "Переменная в аргументе JVM останется буквальным текстом."
                        + " В массиве запуска нет раскрытия переменных оболочкой. Для флагов JVM используйте"
                        + " JAVA_TOOL_OPTIONS или явно организуйте подстановку перед запуском.");
            }
            return;
        }
        DockerChecks checks = context.indexes().module(DockerChecks.class, () -> new DockerChecks(context));
        checks.findings.report(scan, kind);
    }

    private void stages(DockerBuild build) {
        Path path = build.file().path();
        Set<String> seen = new HashSet<>();
        Set<Integer> checked = new HashSet<>();
        for (DockerBuild.Image image : build.images()) {
            Stage stage = image.stage();
            if (!stage.alias().isEmpty()) {
                if (RESERVED.contains(stage.alias())) {
                    findings.add(Kind.ALIAS, path, stage.line(), "Имя этапа зарезервировано BuildKit."
                            + " Задайте другое имя в AS и обновите ссылки --from.");
                } else if (!seen.add(stage.alias())) {
                    findings.add(Kind.ALIAS, path, stage.line(), "Повторное имя этапа сборки."
                            + " Укажите уникальное имя после AS.");
                }
            }
            ContainerCommand entry = image.entry();
            ContainerCommand args = image.command();
            if (!entry.present() || !args.present() || !checked.add(args.line())) {
                continue;
            }
            if (entry.shellForm() && !explicitParameters(entry)) {
                findings.add(Kind.IGNORED, path, args.line(), "Оболочка ENTRYPOINT со строки " + entry.line()
                        + " выполняет собственную команду и не передаёт ей аргументы CMD."
                        + " Используйте массив для ENTRYPOINT и CMD.");
            } else if (entry.words().size() == 1 && entry.words().getFirst().basename().equals("java")
                    && args.shellForm()) {
                findings.add(Kind.IGNORED, path, args.line(), "CMD в форме строки добавит к java путь оболочки"
                        + " и -c вместо параметров JVM. Передайте аргументы массивом.");
            }
        }
        cycles(build);
    }

    private boolean explicitParameters(ContainerCommand entry) {
        String body = entry.words().getLast().text();
        return body.contains("$@") || body.contains("$*") || body.contains("${@}")
                || body.matches(".*\\$\\{?\\d.*");
    }

    private void instructions(DockerBuild build) {
        Path path = build.file().path();
        DockerBuild.Image target = build.target("");
        Map<String, Instruction> last = new HashMap<>();
        DockerLayers layers = new DockerLayers(path, findings);
        for (Instruction instruction : build.instructions()) {
            String keyword = instruction.keyword();
            if (keyword.equals("FROM")) {
                last.clear();
                build.global().missingFrom(instruction.arguments(), name ->
                        findings.add(Kind.UNDEFINED, path, instruction.line(), "Переменная " + name
                                + " используется в FROM. Объявите ARG до первого FROM или задайте значение по умолчанию."));
                layers.reset(target != null && instruction.line() == target.stage().line());
            } else if (SINGLETON.contains(keyword)) {
                Instruction prior = last.put(keyword, instruction);
                if (prior != null) {
                    findings.add(Kind.SHADOWED, path, prior.line(), "Эта инструкция " + keyword
                            + " заменена на строке " + instruction.line() + " того же этапа сборки.");
                }
            } else {
                layers.accept(instruction);
            }
        }
    }

    private void cycles(DockerBuild build) {
        Map<String, String> aliases = new HashMap<>();
        Map<String, Set<String>> graph = new LinkedHashMap<>();
        Map<String, Integer> lines = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        int number = 0;
        for (DockerBuild.Image image : build.images()) {
            String key = Integer.toString(image.stage().line());
            aliases.put(Integer.toString(number++), key);
            String name = image.stage().alias();
            if (!name.isEmpty() && aliases.putIfAbsent(name, key) != null) {
                ambiguous.add(name);
            }
            graph.put(key, new LinkedHashSet<>());
            if (image.parent() != null) {
                String parent = Integer.toString(image.parent().stage().line());
                graph.get(key).add(parent);
                lines.put(key + "/" + parent, image.stage().line());
            }
        }
        ambiguous.forEach(aliases::remove);
        String current = null;
        for (Instruction instruction : build.instructions()) {
            if (instruction.keyword().equals("FROM")) {
                current = Integer.toString(instruction.line());
            } else if (instruction.keyword().equals("COPY") && graph.containsKey(current)) {
                String target = aliases.get(copyFrom(instruction));
                if (target != null) {
                    graph.get(current).add(target);
                    lines.put(current + "/" + target, instruction.line());
                }
            }
        }
        if (lines.isEmpty()) {
            return;
        }
        OrderedCycles cycles = new OrderedCycles(graph);
        Set<String> reported = new HashSet<>();
        for (String id : graph.keySet()) {
            if (reported.contains(id)) {
                continue;
            }
            List<String> cycle = cycles.firstFrom(id);
            if (!cycle.isEmpty()) {
                int line = lines.get(id + "/" + cycle.get(cycle.size() == 1 ? 0 : 1));
                findings.add(Kind.CYCLE, build.file().path(), line, "Цикл зависимостей между этапами Dockerfile."
                        + " Строки FROM " + String.join(" → ", cycle) + " → " + id + ". Проверьте COPY --from.");
                reported.addAll(cycle);
            }
        }
    }

    private String copyFrom(Instruction copy) {
        for (String flag : copy.arguments().split("\\s+")) {
            if (!flag.startsWith("--")) {
                break;
            }
            Matcher source = COPY_FROM.matcher(flag);
            if (source.matches()) {
                return source.group(1).toLowerCase(Locale.ROOT);
            }
        }
        return "";
    }
}
