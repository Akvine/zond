package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.deployment.LaunchWords.Word;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Эффективные флаги HotSpot. У аргументов приложения и JVM разные границы и разный порядок переопределения. */
public final class JvmLaunch {
    private static final Pattern HEAP = Pattern.compile(
            "(-Xmx|-Xms|-XX:MaxHeapSize=|-XX:InitialHeapSize=)(\\d{1,19})([kKmMgGtT]?)");
    private static final Set<String> VALUE_OPTIONS = Set.of("-cp", "-classpath", "--class-path", "-p",
            "--module-path", "--add-exports", "--add-opens", "--add-modules", "--add-reads",
            "--limit-modules", "--patch-module", "--upgrade-module-path", "--source");

    public record Heap(Word flag, long bytes, String source) {
    }

    public record Option(Word flag, String source) {
    }

    private final List<Option> advanced = new ArrayList<>();
    private Heap initial;
    private Heap maximum;
    private Word initialPercentage;
    private Word maximumPercentage;
    private String initialSource;
    private String maximumSource;
    private boolean exit;
    private boolean crash;
    private boolean exitHook;
    private boolean unresolved;
    private int launchLine;

    private JvmLaunch() {
    }

    public static JvmLaunch kubernetes(YamlNode container) {
        Map<String, Word> env = new HashMap<>();
        for (YamlNode entry : container.get("env").items()) {
            YamlNode value = entry.get("value");
            String text = entry.get("valueFrom").exists() ? "$?" : value.text();
            env.put(entry.get("name").text(), new Word(text, value.line()));
        }
        List<Word> command = new ArrayList<>();
        for (String section : List.of("command", "args")) {
            for (YamlNode value : container.get(section).items()) {
                command.add(new Word(value.text(), value.line()));
            }
        }
        return of(command, env, true, container.get("command").items().isEmpty());
    }

    public static JvmLaunch of(List<Word> raw, Map<String, Word> env, boolean kube, boolean imageEntrypoint) {
        return of(LaunchWords.resolve(raw, env, kube), imageEntrypoint || raw.isEmpty());
    }

    public static JvmLaunch of(LaunchWords.Launch resolved, boolean imageEntrypoint) {
        JvmLaunch launch = new JvmLaunch();
        List<Word> command = resolved.command();
        Map<String, Word> env = resolved.environment();
        boolean java = !command.isEmpty() && command.getFirst().basename().equals("java");
        boolean arguments = imageEntrypoint && !command.isEmpty() && command.getFirst().text().startsWith("-");
        if (!java && !arguments && !imageEntrypoint) {
            return launch;
        }
        launch.environment(env, "JAVA_TOOL_OPTIONS");
        launch.environment(env, "JDK_JAVA_OPTIONS");
        if (java || arguments) {
            launch.launchLine = java ? command.getFirst().line() : 0;
            launch.arguments(command, java ? 1 : 0);
        }
        launch.environment(env, "_JAVA_OPTIONS");
        return launch;
    }

    public Optional<Heap> initial() {
        return unresolved ? Optional.empty() : Optional.ofNullable(initial);
    }

    public Optional<Heap> maximum() {
        return unresolved ? Optional.empty() : Optional.ofNullable(maximum);
    }

    public Optional<Word> ignoredPercentage() {
        if (unresolved) {
            return Optional.empty();
        }
        if (maximum != null && maximum.source().equals(maximumSource)) {
            return Optional.of(maximumPercentage);
        }
        if (initial != null && initial.source().equals(initialSource)) {
            return Optional.of(initialPercentage);
        }
        return Optional.empty();
    }

    public boolean exitHook() {
        return exitHook;
    }

    public static boolean takesValue(String option) {
        return VALUE_OPTIONS.contains(option);
    }

    public boolean explicitExit() {
        return exit || crash;
    }

    public List<Option> advancedOptions() {
        return List.copyOf(advanced);
    }

    public boolean unresolved() {
        return unresolved;
    }

    public int launchLine() {
        return launchLine;
    }

    private void environment(Map<String, Word> env, String name) {
        Word options = env.get(name);
        if (options != null) {
            List<Word> words = LaunchWords.words(options);
            if (words.isEmpty() && !options.text().isBlank()) {
                unresolved = true;
            }
            for (Word word : words) {
                apply(word, name);
            }
        }
    }

    private void arguments(List<Word> command, int start) {
        for (int i = start; i < command.size(); i++) {
            Word word = command.get(i);
            String option = word.text();
            if (VALUE_OPTIONS.contains(option)) {
                i++;
                continue;
            }
            if (option.startsWith("$") || option.startsWith("@")) {
                unresolved = true;
                return;
            }
            if (!option.startsWith("-") || option.equals("-jar") || option.equals("-m")
                    || option.equals("--module") || option.startsWith("--module=") || option.equals("--")) {
                return;
            }
            apply(word, "command");
        }
    }

    private void apply(Word option, String source) {
        String flag = option.text();
        if (flag.startsWith("-XX:")) {
            advanced.add(new Option(option, source));
        }
        if (flag.startsWith("$") || flag.startsWith("@") || flag.contains("{{")) {
            unresolved = true;
        } else if (flag.startsWith("-XX:MaxRAMPercentage=")) {
            maximumPercentage = option;
            maximumSource = source;
        } else if (flag.startsWith("-XX:InitialRAMPercentage=")) {
            initialPercentage = option;
            initialSource = source;
        } else if (flag.equals("-XX:+ExitOnOutOfMemoryError") || flag.equals("-XX:-ExitOnOutOfMemoryError")) {
            exit = flag.charAt(4) == '+';
        } else if (flag.equals("-XX:+CrashOnOutOfMemoryError") || flag.equals("-XX:-CrashOnOutOfMemoryError")) {
            crash = flag.charAt(4) == '+';
        } else if (flag.startsWith("-XX:OnOutOfMemoryError=")) {
            exitHook = !flag.substring(flag.indexOf('=') + 1).isBlank();
        } else if (flag.startsWith("-Xmx") || flag.startsWith("-Xms")
                || flag.startsWith("-XX:MaxHeapSize=") || flag.startsWith("-XX:InitialHeapSize=")) {
            heap(option, source);
        }
    }

    private void heap(Word option, String source) {
        Matcher match = HEAP.matcher(option.text());
        if (!match.matches()) {
            unresolved = true;
            return;
        }
        try {
            int bits = " KMGT".indexOf(match.group(3).toUpperCase(Locale.ROOT)) * 10;
            long bytes = Math.multiplyExact(Long.parseLong(match.group(2)), 1L << bits);
            if (bytes == 0) {
                unresolved = true;
                return;
            }
            Heap size = new Heap(option, bytes, source);
            if (match.group(1).equals("-Xms") || match.group(1).equals("-XX:InitialHeapSize=")) {
                initial = size;
            } else {
                maximum = size;
            }
        } catch (NumberFormatException | ArithmeticException overflow) {
            unresolved = true;
        }
    }
}
