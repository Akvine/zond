package ru.akvine.zond.loaders;

import ru.akvine.zond.parsers.GradleScript.Statement;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Один граф extendsFrom для зависимостей между проектами, JAR и платформ с версиями. */
public final class GradleConfigurations {
    private static final Pattern EXTENDS = Pattern.compile(
            "(?:configurations\\.)?(\\w+)\\.extendsFrom\\(\\s*((?:configurations\\.)?\\w+"
                    + "(?:\\s*,\\s*(?:configurations\\.)?\\w+)*)\\s*\\)");
    private static final Pattern MATCH = Pattern.compile("it\\.name\\.endsWith\\(['\"]Classpath['\"]\\)");
    private static final Pattern NAME = Pattern.compile("^(\\w+)\\b");
    private static final Set<String> STANDARD = Set.of("implementation", "compileOnly", "api", "compileOnlyApi",
            "provided", "providedCompile", "compile", "testImplementation", "testCompileOnly", "testCompile", "testApi",
            "testFixturesApi", "testFixturesImplementation", "testFixturesCompileOnly", "testFixturesCompileOnlyApi");
    private static final Set<String> SHARED = Set.of("compileClasspath", "testCompileClasspath",
            "testFixturesCompileClasspath");
    private final Map<String, Set<String>> parents = new HashMap<>();

    public GradleConfigurations(List<Statement> statements) {
        for (int i = 0; i < statements.size(); i++) {
            Matcher link = EXTENDS.matcher(statements.get(i).text());
            if (!link.matches()) {
                continue;
            }
            boolean common = link.group(1).equals("it") && i >= 3
                    && statements.get(i - 3).text().equals("matching")
                    && MATCH.matcher(statements.get(i - 2).text()).matches()
                    && statements.get(i - 1).text().equals(".all");
            for (String configuration : common ? SHARED : Set.of(link.group(1))) {
                Set<String> inherited = parents.computeIfAbsent(configuration, key -> new HashSet<>());
                for (String parent : link.group(2).split(",")) {
                    inherited.add(parent.strip().replace("configurations.", ""));
                }
            }
        }
    }

    public Set<String> reachable(Set<String> names) {
        Set<String> all = new HashSet<>(names);
        ArrayDeque<String> pending = new ArrayDeque<>(names);
        while (!pending.isEmpty()) {
            String configuration = pending.removeFirst();
            for (String parent : parents.getOrDefault(configuration, Set.of())) {
                if (all.add(parent)) {
                    pending.addLast(parent);
                }
            }
        }
        return all;
    }

    public Set<String> compile(String classpath, Set<String> names) {
        Set<String> all = reachable(names);
        all.addAll(reachable(Set.of(classpath)));
        return all;
    }

    /** Зависимость, подключённая только к compileClasspath, не экспортируется потребителям. */
    public List<Statement> normalize(List<Statement> declarations) {
        if (parents.isEmpty()) {
            return declarations;
        }
        List<Statement> result = new ArrayList<>();
        Map<String, String> main = aliases("", "compileClasspath");
        Map<String, String> tests = aliases("test", "testCompileClasspath");
        Map<String, String> fixtures = aliases("testFixtures", "testFixturesCompileClasspath");
        for (Statement item : declarations) {
            Matcher name = NAME.matcher(item.text());
            if (item.constraint() || !name.find()) {
                result.add(item);
                continue;
            }
            String configuration = name.group(1);
            if (!main.containsKey(configuration) && !tests.containsKey(configuration)
                    && !fixtures.containsKey(configuration)) {
                result.add(item);
                continue;
            }
            String suffix = item.text().substring(name.end());
            if (main.containsKey(configuration)) {
                result.add(new Statement(item.line(), main.get(configuration) + suffix, false));
            } else if (tests.containsKey(configuration)) {
                result.add(new Statement(item.line(), tests.get(configuration) + suffix, false));
            }
            if (fixtures.containsKey(configuration)) {
                result.add(new Statement(item.line(), fixtures.get(configuration) + suffix, false));
            }
        }
        return result;
    }

    private Map<String, String> aliases(String prefix, String classpath) {
        String exported = prefix.isEmpty() ? "api" : prefix + "Api";
        String publicOnly = prefix.isEmpty() ? "compileOnlyApi" : prefix + "CompileOnlyApi";
        String implementation = prefix.isEmpty() ? "implementation" : prefix + "Implementation";
        String privateOnly = prefix.isEmpty() ? "compileOnly" : prefix + "CompileOnly";
        Set<String> api = reachable(Set.of(exported, publicOnly));
        Set<String> names = compile(classpath, Set.of(exported, publicOnly, implementation, privateOnly));
        names.removeAll(Set.of(classpath, exported, publicOnly, implementation, privateOnly));
        names.removeAll(STANDARD);
        Map<String, String> result = new HashMap<>();
        for (String name : names) {
            result.put(name, api.contains(name) ? exported : implementation);
        }
        return result;
    }
}
