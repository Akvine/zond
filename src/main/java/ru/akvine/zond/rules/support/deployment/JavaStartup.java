package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.rules.support.deployment.LaunchWords.Word;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Границы параметров JVM. После имени класса, модуля или архива идут аргументы самого приложения. */
public record JavaStartup(ContainerCommand command, LaunchWords.Launch process, JvmLaunch jvm,
                          boolean application, int literalIndex) {
    private static final Set<String> PRINT_ONLY = Set.of("-version", "--version", "-help", "--help", "-h",
            "-?", "-X", "--list-modules", "--describe-module", "--dry-run", "--validate-modules");
    private static final Pattern REFERENCE = Pattern.compile("\\$(?:[a-zA-Z_]\\w*|\\{[a-zA-Z_]\\w*[^}]*})");
    private static final Pattern CLASS_NAME = Pattern.compile("[\\p{javaJavaIdentifierStart}]"
            + "[\\p{javaJavaIdentifierPart}.]*(?:/[\\p{javaJavaIdentifierPart}.]+)?");

    public static JavaStartup resolve(ContainerCommand command, Map<String, Word> environment, boolean kube) {
        LaunchWords.Launch process = LaunchWords.resolve(command.words(), environment, kube);
        JvmLaunch jvm = JvmLaunch.of(process, false);
        List<Word> words = process.command();
        if (jvm.launchLine() > 0) {
            for (int i = 1; i < words.size(); i++) {
                Word word = words.get(i);
                String option = word.text();
                boolean path = option.equals("-jar") || option.equals("-m") || option.equals("--module");
                if (PRINT_ONLY.contains(option)) {
                    break;
                }
                if (path || JvmLaunch.takesValue(option)) {
                    if (++i >= words.size()) {
                        break;
                    }
                    word = words.get(i);
                }
                if (literal(process, word.text()) && (path || option.startsWith("-") || option.startsWith("$"))) {
                    return new JavaStartup(command, process, jvm, false, i);
                }
                if (path || option.startsWith("--module=") || CLASS_NAME.matcher(option).matches()
                        || option.endsWith(".java")) {
                    return new JavaStartup(command, process, jvm, true, 0);
                }
                if (!option.startsWith("-") && !option.startsWith("$") && !option.startsWith("@")) {
                    break;
                }
            }
        }
        return new JavaStartup(command, process, jvm, false, 0);
    }

    private static boolean literal(LaunchWords.Launch process, String text) {
        if (process.shell()) {
            return text.contains("\\$") && REFERENCE.matcher(text).find();
        }
        return REFERENCE.matcher(text).find();
    }

    public int literalLine() {
        return literalIndex == 0 ? 0 : process.command().get(literalIndex).line();
    }

    public boolean unusedOptions(int forwarded) {
        Word options = process.environment().get("JAVA_OPTS");
        return application && options != null && !options.text().isBlank() && !options.text().equals("$?")
                && options.line() != forwarded && !process.optionsUsed();
    }

    public boolean noExit() {
        return application && !jvm.explicitExit() && !jvm.exitHook();
    }

    public boolean signalRisk() {
        return application && process.shell() && !process.exec();
    }
}
