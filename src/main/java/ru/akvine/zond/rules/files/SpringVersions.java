package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.GradleScript;
import ru.akvine.zond.parsers.XmlElement;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Версии Spring Boot, названные в файлах сборки проекта
 */
public final class SpringVersions {
    private SpringVersions() {
    }

    private static final String NUMBER = "(\\d{1,9})\\.(\\d{1,9})(?:\\.(\\d{1,9}))?(?!\\d|\\.\\d)";

    // id 'org.springframework.boot' version '3.2.1', spring-boot-gradle-plugin:3.2.1, springBootVersion = '3.2.1',
    // <spring-boot.version>3.2.1</spring-boot.version>
    private static final List<Pattern> INLINE = List.of(
            Pattern.compile("org\\.springframework\\.boot['\")]*\\s+version\\s*\\(?\\s*['\"]" + NUMBER),
            Pattern.compile("spring-boot-(?:gradle-plugin|dependencies|starter-parent):" + NUMBER),
            Pattern.compile("(?i)spring[-_.]?boot[-_.]?version['\"]?\\s*[=:>]\\s*['\"]?" + NUMBER));
    private static final Pattern EXACT = Pattern.compile("^" + NUMBER + "(?:[.-][a-zA-Z][\\w.-]*)?$");
    private static final Set<String> BOM = Set.of("spring-boot-starter-parent", "spring-boot-dependencies");

    // Jmix 1.x собран на Spring Boot 2.x и версию Boot в сборке не называет
    private static final Pattern JMIX_ONE = Pattern.compile(
            "io\\.jmix['\")]*\\s+version\\s*\\(?\\s*['\"]1\\.|jmix-gradle-plugin:1\\.|jmix-bom:1\\.");
    private static final Version JMIX_ONE_BOOT = new Version(2, 7, 0);

    public record Version(int major, int minor, int patch) {
        public boolean isAtLeast(int otherMajor, int otherMinor, int otherPatch) {
            if (major != otherMajor) {
                return major > otherMajor;
            }
            if (minor != otherMinor) {
                return minor > otherMinor;
            }
            return patch >= otherPatch;
        }
    }

    /**
     * Место в файле сборки, где названа версия Spring Boot
     *
     * @param line     номер строки с версией, с единицы
     * @param inferred версия в файле не названа, а выведена из другой: Jmix 1.x собран на Spring Boot 2.7
     */
    public record Declared(Version version, TextFile file, int line, boolean inferred) {
    }

    /**
     * @return все версии Spring Boot, найденные в pom.xml и build.gradle; у многомодульного проекта их может
     * быть несколько. Пусто, если версия задана не в файлах сборки
     */
    public static List<Version> boot(List<TextFile> files) {
        return declarations(files).stream().map(Declared::version).toList();
    }

    /**
     * @return то же, что {@link #boot(List)}, но вместе с файлом и строкой, где версия записана
     */
    public static List<Declared> declarations(List<TextFile> files) {
        return declarations(files, new MavenPoms(files));
    }

    private static List<Declared> declarations(List<TextFile> files, MavenPoms poms) {
        List<Declared> result = new ArrayList<>();
        for (TextFile file : files) {
            if (TextFiles.isPom(file)) {
                Map<XmlElement, Declared> declarations = new LinkedHashMap<>();
                poms.root(file).ifPresent(project -> maven(file, project, declarations));
                result.addAll(declarations.values());
            } else if (TextFiles.isGradle(file)) {
                gradle(file, result);
            }
        }
        return List.copyOf(result);
    }

    /** Модули разделяют разбор сборочных файлов. Список для каждого правила ограничивается его контекстом. */
    public static List<Declared> folder(ScanContext context) {
        return index(context).all;
    }

    public static List<Declared> module(ScanContext context) {
        Index index = index(context);
        if (context.textFiles() == context.folderFiles()) {
            return index.all;
        }
        return context.indexes().module(Selection.class, () -> {
            List<Declared> entries = new ArrayList<>();
            for (TextFile file : context.textFiles()) {
                List<Declared> matches = index.byFile.get(file.path());
                if (matches != null) {
                    entries.addAll(matches);
                }
            }
            return new Selection(List.copyOf(entries));
        }).entries;
    }

    private static Index index(ScanContext context) {
        return context.indexes().project(Index.class, () -> new Index(context.folderFiles(), MavenPoms.of(context)));
    }

    public static final class Index {
        private final List<Declared> all;
        private final Map<Path, List<Declared>> byFile = new HashMap<>();

        private Index(List<TextFile> files, MavenPoms poms) {
            all = declarations(files, poms);
            for (Declared item : all) {
                byFile.computeIfAbsent(item.file().path(), ignored -> new ArrayList<>()).add(item);
            }
        }
    }

    public record Selection(List<Declared> entries) {
    }

    private static void gradle(TextFile file, List<Declared> result) {
        Map<String, String> variables = new HashMap<>();
        for (GradleScript.Statement statement : GradleScript.read(file.lines())) {
            if (statement.constraint()) {
                continue;
            }
            statement.readVariable(variables);
            String text = GradleScript.substitute(statement.text(), variables);
            for (Pattern pattern : INLINE) {
                Matcher matcher = pattern.matcher(text);
                if (matcher.find()) {
                    result.add(new Declared(version(matcher), file, statement.line(), false));
                }
            }
            if (JMIX_ONE.matcher(text).find()) {
                result.add(new Declared(JMIX_ONE_BOOT, file, statement.line(), true));
            }
        }
    }

    private static void maven(TextFile file, XmlElement project, Map<XmlElement, Declared> result) {
        Map<String, XmlElement> properties = new LinkedHashMap<>();
        project.child("properties").ifPresent(parent ->
                parent.children().forEach(property -> properties.put(property.name(), property)));
        project.child("parent").ifPresent(parent -> artifact(file, parent, properties, result));
        project.child("dependencyManagement").flatMap(management -> management.child("dependencies"))
                .ifPresent(list -> list.children("dependency").forEach(item -> artifact(file, item, properties, result)));
        project.child("dependencies").ifPresent(list ->
                list.children("dependency").forEach(item -> artifact(file, item, properties, result)));
        for (XmlElement property : properties.values()) {
            if (ConfigKeys.normalize(property.name()).replace(".", "").equals("springbootversion")) {
                number(file, property, result);
            }
        }
    }

    private static void artifact(TextFile file, XmlElement reference, Map<String, XmlElement> properties,
                                 Map<XmlElement, Declared> result) {
        String group = reference.childText("groupId");
        if (!BOM.contains(reference.childText("artifactId")) || !group.isEmpty() && !group.equals("org.springframework.boot")) {
            return;
        }
        XmlElement declaration = reference.child("version").orElse(null);
        for (int level = 0; level < 16 && declaration != null; level++) {
            String text = declaration.text();
            if (!text.startsWith("${") || !text.endsWith("}")) {
                number(file, declaration, result);
                return;
            }
            declaration = properties.get(text.substring(2, text.length() - 1));
        }
    }

    private static void number(TextFile file, XmlElement declaration, Map<XmlElement, Declared> result) {
        Matcher matcher = EXACT.matcher(declaration.text());
        if (matcher.matches()) {
            result.putIfAbsent(declaration, new Declared(version(matcher), file, declaration.line(), false));
        }
    }

    private static Version version(Matcher matcher) {
        return new Version(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)),
                matcher.group(3) == null ? 0 : Integer.parseInt(matcher.group(3)));
    }
}
