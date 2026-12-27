package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.rules.files.Dockerfiles.Instruction;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.deployment.LaunchWords.Word;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Рассматривает операции внутри одного этапа. Содержимое промежуточного этапа не приписывается итоговому образу. */
public final class DockerLayers {
    private static final Pattern ARCHIVE = Pattern.compile("[\\w./-]+\\.(?:zip|tar|tgz|tar\\.(?:gz|xz|bz2)|jar|war)");
    private static final Pattern SPLIT = Pattern.compile("&&|;");
    private static final Pattern ENVIRONMENT = Pattern.compile("[A-Za-z_]\\w*=\\S+");
    private static final Pattern GRADLE_TASK = Pattern.compile("(?:(?:[\\w-]*:)++)?(?:dependencies|resolveDependencies)");
    private final Path path;
    private final FileFindings<DockerChecks.Kind> findings;
    private final Map<String, Integer> archives = new HashMap<>();
    private boolean runtime;
    private int sourceLine;
    private int updateLine;

    public DockerLayers(Path path, FileFindings<DockerChecks.Kind> findings) {
        this.path = path;
        this.findings = findings;
    }

    public void reset(boolean last) {
        runtime = last;
        sourceLine = 0;
        updateLine = 0;
        archives.clear();
    }

    public void accept(Instruction instruction) {
        String args = instruction.arguments();
        if (args.length() > 32_768) {
            return;
        }
        if (instruction.keyword().equals("COPY")) {
            copy(args, instruction.line());
        } else if (instruction.keyword().equals("RUN") && !args.contains("<<")) {
            run(args, instruction.line());
        }
    }

    private void copy(String args, int line) {
        String inputs = args;
        while (inputs.startsWith("--")) {
            int boundary = inputs.indexOf(' ');
            if (inputs.startsWith("--from=") || boundary == -1) {
                return;
            }
            inputs = inputs.substring(boundary + 1).stripLeading();
        }
        List<String> paths = inputs.startsWith("[") ? ContainerCommand.jsonArray(inputs).orElse(List.of())
                : LaunchWords.words(new Word(inputs, line)).stream().map(Word::text).toList();
        if (paths.size() < 2) {
            return;
        }
        String destination = paths.getLast();
        for (String file : paths.subList(0, paths.size() - 1)) {
            String name = file.startsWith("./") ? file.substring(2) : file;
            if (name.isEmpty() || name.equals(".") || name.equals("src") || name.startsWith("src/")
                    || name.contains("/src/") || name.endsWith("/src")) {
                sourceLine = line;
            }
            if (runtime && destination.startsWith("/") && ARCHIVE.matcher(name).matches()) {
                String target = destination.endsWith("/") ? destination + name.substring(name.lastIndexOf('/') + 1)
                        : destination;
                if (ARCHIVE.matcher(target).matches()) {
                    archives.put(target, line);
                }
            }
        }
    }

    private void run(String text, int line) {
        String command = text;
        boolean mavenCache = false;
        boolean gradleCache = false;
        while (command.startsWith("--")) {
            int boundary = command.indexOf(' ');
            if (boundary < 0) {
                return;
            }
            String flag = command.substring(0, boundary);
            if (flag.startsWith("--mount=") && flag.contains("type=cache")) {
                mavenCache |= flag.contains("/.m2");
                gradleCache |= flag.contains("/.gradle") || flag.contains("GRADLE_USER_HOME");
            }
            command = command.substring(boundary + 1).stripLeading();
        }
        if (command.contains("\"") && (command.contains("&&") || command.contains(";"))
                || command.contains("'") && command.contains("&&") || command.contains("||")) {
            return;
        }
        for (String part : SPLIT.split(command)) {
            String[] words = part.trim().split("\\s+");
            int index = 0;
            while (index < words.length && ENVIRONMENT.matcher(words[index]).matches()) {
                index++;
            }
            if (index >= words.length - 1) {
                continue;
            }
            String tool = words[index].substring(words[index].lastIndexOf('/') + 1);
            List<String> args = List.of(words).subList(index + 1, words.length);
            switch (tool) {
                case "apt-get", "apt" -> packages(args, line);
                case "mvn", "mvnw" -> {
                    if (!mavenCache && args.contains("dependency:go-offline")) {
                        dependencies("Maven", line);
                    }
                }
                case "gradle", "gradlew" -> {
                    if (!gradleCache && args.stream().anyMatch(a -> GRADLE_TASK.matcher(a).matches())) {
                        dependencies("Gradle", line);
                    }
                }
                case "rm" -> deleted(args, line);
                default -> {
                    // Прочие команды не дают достоверных сведений о пакетах и пути к архиву.
                }
            }
        }
    }

    private void dependencies(String tool, int line) {
        if (sourceLine > 0) {
            findings.add(DockerChecks.Kind.DEPENDENCIES, path, line, "Исходники скопированы на строке " + sourceLine
                    + " до отдельной загрузки зависимостей " + tool + ". Если задача не читает исходники,"
                    + " перенесите COPY после неё или подключите кеш сборщика через RUN --mount=type=cache.");
            sourceLine = 0;
        }
    }

    private void packages(List<String> args, int line) {
        for (String arg : args) {
            if (arg.equals("update")) {
                updateLine = line;
                break;
            }
            if (arg.equals("install")) {
                if (updateLine > 0 && updateLine != line) {
                    findings.add(DockerChecks.Kind.PACKAGES, path, line, "Индекс пакетов обновляется в отдельном"
                            + " слое на строке " + updateLine + ". Кеш сборки может вернуть устаревшие списки."
                            + " Соедините apt-get update и установку в одном RUN.");
                }
                updateLine = 0;
                break;
            }
        }
    }

    private void deleted(List<String> args, int line) {
        for (String arg : args) {
            Integer from = archives.remove(arg);
            if (from != null) {
                findings.add(DockerChecks.Kind.DELETED, path, line, "Удалённый архив остаётся в слое COPY со строки "
                        + from + ". Для уменьшения размера образа распакуйте его на промежуточном этапе"
                        + " или читайте через RUN --mount=type=bind.");
            }
        }
    }
}
