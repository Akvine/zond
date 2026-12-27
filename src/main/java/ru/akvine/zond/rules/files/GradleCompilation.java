package ru.akvine.zond.rules.files;

import ru.akvine.zond.parsers.GradleScript;
import ru.akvine.zond.rules.files.JavaCompilation.Level;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Прямые настройки JavaCompile и JavaPluginExtension в Groovy и Kotlin DSL. Код Gradle не исполняется. */
public final class GradleCompilation {
    private static final Pattern OTHER_TASK = Pattern.compile(
            "(?:\\bcompile(?!Java\\b)\\w+Java\\b|\\b(?:test|Test|testFixtures|testing|javadoc|publishing)\\b"
                    + "|\\b(?:named|register)(?:<[^>]+>)?\\(\\s*['\"](?!compileJava['\"])|\\b(?:if|else|when)\\b)");
    private static final Pattern SETTING = Pattern.compile(
            "^(?:(?:tasks\\.)?compileJava\\.|java\\.)?(?:toolchain\\.)?"
                    + "(options\\.release|sourceCompatibility|targetCompatibility|languageVersion|jvmTarget)"
                    + "(?:\\s*\\.set\\s*\\((.*)\\)|\\s*\\((.*)\\)|\\s*=\\s*(.+)|\\s+([^=].*))$");
    private static final Pattern COMPILER_OVERRIDE = Pattern.compile(
            "^(?:(?:tasks\\.)?compileJava\\.)?(?:javaCompiler\\b|options\\.forkOptions\\.(?:executable|javaHome)\\b)");
    private static final Pattern COMPILER_ARGS = Pattern.compile(
            "^(?:(?:tasks\\.)?compileJava\\.)?options\\.compilerArgs\\s*(\\+=|=|\\.add(?:All)?\\s*\\()");
    private static final Pattern STRING = Pattern.compile("['\"]([^'\"]*)['\"]");
    private static final Pattern VARIABLE = Pattern.compile(
            "^(?:val\\s+|def\\s+|ext\\.|final\\s+int\\s+)(\\w+)\\s*(?::\\s*Int\\s*)?=\\s*(.+)$");
    private static final Pattern VERSION_CALL = Pattern.compile(
            "(?:JavaLanguageVersion\\.of|JavaVersion\\.toVersion)\\s*\\((.*)\\)");

    private GradleCompilation() {
    }

    public static JavaCompilation read(List<String> lines) {
        Map<String, Level> settings = new HashMap<>();
        Map<String, String> variables = new HashMap<>();
        List<String> arguments = new ArrayList<>();
        boolean compilerOverride = false;
        for (GradleScript.Statement statement : GradleScript.read(lines, GradleCompilation::mainBlock)) {
            if (COMPILER_OVERRIDE.matcher(statement.text()).find()) {
                compilerOverride = true;
            }
            Matcher variable = VARIABLE.matcher(statement.text());
            if (variable.matches()) {
                variables.put(variable.group(1), resolve(variable.group(2), variables));
                continue;
            }
            Matcher args = COMPILER_ARGS.matcher(statement.text());
            if (args.find()) {
                if (args.group(1).equals("=")) {
                    arguments.clear();
                }
                Matcher values = STRING.matcher(statement.text());
                while (values.find()) {
                    arguments.add(resolve(values.group(), variables));
                }
                continue;
            }
            Matcher setting = SETTING.matcher(statement.text());
            if (setting.matches()) {
                String value = resolve(argument(setting), variables);
                settings.put(setting.group(1), Level.parse(value, statement.line()));
            }
        }
        Level absent = JavaCompilation.ABSENT;
        return new JavaCompilation(settings.getOrDefault("options.release", absent),
                settings.getOrDefault("targetCompatibility", absent),
                settings.getOrDefault("sourceCompatibility", absent),
                compilerOverride ? absent : settings.getOrDefault("languageVersion", absent),
                settings.getOrDefault("jvmTarget", absent), JavacModules.parse(arguments));
    }

    private static boolean mainBlock(String header) {
        return !OTHER_TASK.matcher(header).find() && !header.contains(".launcherFor")
                && !header.contains(".compilerFor") && !header.contains(".javadocToolFor");
    }

    private static String argument(Matcher setting) {
        for (int group = 2; group <= setting.groupCount(); group++) {
            if (setting.group(group) != null) {
                return setting.group(group);
            }
        }
        return "";
    }

    private static String resolve(String expression, Map<String, String> variables) {
        String value = expression.trim();
        Matcher call = VERSION_CALL.matcher(value);
        if (call.matches()) {
            value = call.group(1).trim();
        }
        if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                || value.startsWith("'") && value.endsWith("'"))) {
            String literal = value.substring(1, value.length() - 1);
            if (literal.startsWith("$") && literal.length() <= 128 && literal.indexOf('$', 1) < 0) {
                return GradleScript.substitute(literal, variables);
            }
            return literal;
        }
        return variables.getOrDefault(value, value);
    }
}
