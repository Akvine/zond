package ru.akvine.zond.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;
import ru.akvine.zond.parsers.JsonHeader;
import ru.akvine.zond.parsers.OpenApiFormat;
import ru.akvine.zond.parsers.YamlParser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Что за файл перед нами. Часть файлов узнается по имени (pom.xml, Dockerfile), часть - только по содержимому:
 * журнал Liquibase и манифест Kubernetes могут называться как угодно.
 */
@AllArgsConstructor
@Getter
public enum TextFileType {
    SQL(FileKind.SQL),
    QUERY_PLAN(FileKind.SQL),
    PROTOBUF(FileKind.PROTOBUF),
    MONGODB(FileKind.NOSQL),
    CQL(FileKind.NOSQL),
    OPENAPI(FileKind.OPENAPI),
    LIQUIBASE_XML(FileKind.SQL),
    LIQUIBASE_YAML(FileKind.SQL),
    // Маппер MyBatis: тексты запросов в <select>, <update>, <insert>, <delete>
    MYBATIS_MAPPER(FileKind.SQL),
    POM(FileKind.BUILD_FILES),
    GRADLE(FileKind.BUILD_FILES),
    LOMBOK_CONFIG(FileKind.BUILD_FILES),
    DOCKERFILE(FileKind.DOCKER),
    COMPOSE(FileKind.DOCKER),
    MESSAGES(FileKind.MESSAGES),
    JMIX_SCREEN(FileKind.CONFIG),
    SPRING_PROPERTIES(FileKind.CONFIG),
    JUNIT_PROPERTIES(FileKind.CONFIG),
    LOGBACK(FileKind.LOGGING),
    LOG4J2(FileKind.LOGGING),
    KUBERNETES(FileKind.KUBERNETES),
    // values.yaml чарта Helm: из него шаблоны собирают манифесты
    HELM_VALUES(FileKind.KUBERNETES),
    GITLAB_CI(FileKind.CI),
    GITHUB_WORKFLOW(FileKind.CI),
    SENSITIVE_RESOURCE(FileKind.SENSITIVE_FILES);

    private static final String CQL_SUFFIX = ".cql";
    private static final String PROTO_SUFFIX = ".proto";
    private static final Pattern SQL_NAME = Pattern.compile(".*\\.sql");
    private static final Pattern XML_NAME = Pattern.compile(".*\\.xml");
    private static final Pattern YAML_NAME = Pattern.compile(".*\\.ya?ml");
    private static final Pattern GRADLE_NAME = Pattern.compile("build\\.gradle(\\.kts)?");
    private static final Pattern DOCKERFILE_NAME = Pattern.compile("dockerfile(\\..*)?|.*\\.dockerfile");
    private static final String DOCKERIGNORE = ".dockerignore";
    private static final Pattern MESSAGES_NAME = Pattern.compile("messages.*\\.properties");
    private static final Pattern LOGBACK_NAME = Pattern.compile("logback.*\\.xml");
    private static final Pattern LOG4J2_NAME = Pattern.compile("log4j2.*\\.xml");
    private static final Pattern COMPOSE_NAME = Pattern.compile("(docker-)?compose.*\\.ya?ml");
    private static final Pattern GITLAB_CI_NAME = Pattern.compile("\\.gitlab-ci.*\\.ya?ml");
    // values.yaml, values-prod.yaml, values.tst.yml
    private static final Pattern HELM_VALUES_NAME = Pattern.compile("values([._-].*)?\\.ya?ml");
    private static final List<String> HELM_CHART_NAMES = List.of("Chart.yaml", "Chart.yml");

    // Настройки Spring читает и разбирает ConfigLoader
    private static final Pattern SPRING_CONFIG_NAME = Pattern.compile("(application|bootstrap).*\\.ya?ml");
    private static final String TEST_SETTINGS = "junit-platform.properties";
    private static final String FRAMEWORK_PROPERTIES = "spring.properties";
    private static final String LOMBOK_NAME = "lombok.config";
    private static final String POM_NAME = "pom.xml";
    private static final String GITHUB_DIRECTORY = ".github";
    private static final String WORKFLOWS_DIRECTORY = "workflows";

    private static final String LIQUIBASE_XML_ROOT = "<databaseChangeLog";
    private static final Pattern MYBATIS_MAPPER_ROOT = Pattern.compile("<mapper(?:\\s|$)");
    private static final Pattern MYBATIS_NAMESPACE = Pattern.compile("\\bnamespace\\s*(?:=|$)");
    private static final Pattern LIQUIBASE_YAML_ROOT = Pattern.compile("^databaseChangeLog\\s*:.*");
    private static final Pattern KUBERNETES_API_VERSION = Pattern.compile("^apiVersion\\s*:.*");
    private static final Pattern KUBERNETES_KIND = Pattern.compile("^kind\\s*:.*");

    /**
     * Настройка, которой проверка таких файлов отключается
     */
    private final FileKind kind;

    /**
     * @return true, если файл с таким именем может оказаться проверяемым и его стоит прочитать
     */
    public static boolean isCandidate(Path path) {
        return isCandidate(path, kind -> true);
    }

    public static boolean requiresContent(Path path) {
        String name = lowerName(path);
        if (name.endsWith(".xml")) {
            return !POM_NAME.equals(name) && !LOGBACK_NAME.matcher(name).matches() && !LOG4J2_NAME.matcher(name).matches();
        }
        if (name.endsWith(".yml") || name.endsWith(".yaml")) {
            return !SPRING_CONFIG_NAME.matcher(name).matches() && !COMPOSE_NAME.matcher(name).matches()
                    && !GITLAB_CI_NAME.matcher(name).matches() && !isGithubWorkflow(path);
        }
        return name.endsWith(".json");
    }

    /** Для неоднозначных XML, JSON и YAML решение принимается после чтения заголовка. */
    public static boolean isCandidate(Path path, Predicate<FileKind> allowed) {
        String name = lowerName(path);
        if (name.endsWith(".json")) {
            return allowed.test(FileKind.OPENAPI) || allowed.test(FileKind.KUBERNETES) || allowed.test(FileKind.SQL);
        }
        if (name.endsWith(".xml")) {
            if (POM_NAME.equals(name)) {
                return allowed.test(FileKind.BUILD_FILES);
            }
            if (LOGBACK_NAME.matcher(name).matches() || LOG4J2_NAME.matcher(name).matches()) {
                return allowed.test(FileKind.LOGGING);
            }
            return allowed.test(FileKind.SQL) || allowed.test(FileKind.CONFIG);
        }
        if (name.endsWith(".yml") || name.endsWith(".yaml")) {
            if (SPRING_CONFIG_NAME.matcher(name).matches()) {
                return false;
            }
            if (COMPOSE_NAME.matcher(name).matches()) {
                return allowed.test(FileKind.DOCKER);
            }
            if (GITLAB_CI_NAME.matcher(name).matches() || isGithubWorkflow(path)) {
                return allowed.test(FileKind.CI);
            }
            return allowed.test(FileKind.OPENAPI) || allowed.test(FileKind.SQL) || allowed.test(FileKind.KUBERNETES);
        }
        return byName(path, name).filter(type -> allowed.test(type.getKind())).isPresent();
    }

    /**
     * @return вид файла либо пусто, если проверять в нем нечего
     */
    public static Optional<TextFileType> of(Path path, List<String> lines) {
        String name = lowerName(path);
        if (name.endsWith(".json")) {
            return JsonHeader.of(lines);
        }
        if (XML_NAME.matcher(name).matches()) {
            return ofXml(name, lines);
        }
        if (YAML_NAME.matcher(name).matches()) {
            return SPRING_CONFIG_NAME.matcher(name).matches() ? Optional.empty() : ofYaml(path, name, lines);
        }
        return byName(path, name);
    }

    private static Optional<TextFileType> byName(Path path, String name) {
        if (name.endsWith(PROTO_SUFFIX)) {
            return Optional.of(PROTOBUF);
        }
        if (name.endsWith(CQL_SUFFIX)) {
            return Optional.of(CQL);
        }
        if (mongoScript(path, name)) {
            return Optional.of(MONGODB);
        }
        if (SQL_NAME.matcher(name).matches()) {
            return Optional.of(SQL);
        }
        if (GRADLE_NAME.matcher(name).matches()) {
            return Optional.of(GRADLE);
        }
        // Dockerfile.dockerignore - список исключений, а не Dockerfile
        if (DOCKERFILE_NAME.matcher(name).matches() && !name.endsWith(DOCKERIGNORE)) {
            return Optional.of(DOCKERFILE);
        }
        if (LOMBOK_NAME.equals(name)) {
            return Optional.of(LOMBOK_CONFIG);
        }
        if (TEST_SETTINGS.equals(name)) {
            return Optional.of(JUNIT_PROPERTIES);
        }
        if (FRAMEWORK_PROPERTIES.equals(name)) {
            return Optional.of(SPRING_PROPERTIES);
        }
        return MESSAGES_NAME.matcher(name).matches() ? Optional.of(MESSAGES) : Optional.empty();
    }

    private static boolean mongoScript(Path path, String name) {
        if (name.endsWith(".mongosh") || name.endsWith(".mongodb") || name.endsWith(".mongo.js")
                || name.endsWith(".mongosh.js") || name.endsWith(".mongodb.js")) {
            return true;
        }
        if (!name.endsWith(".js")) {
            return false;
        }
        Path parent = path.getParent();
        if (parent == null || parent.getFileName() == null) {
            return false;
        }
        String directory = lowerName(parent);
        return directory.equals("docker-entrypoint-initdb.d") || directory.equals("mongosh")
                || directory.equals("mongodb") || directory.equals("mongo-init");
    }

    private static Optional<TextFileType> ofXml(String name, List<String> lines) {
        if (POM_NAME.equals(name)) {
            return Optional.of(POM);
        }
        if (LOGBACK_NAME.matcher(name).matches()) {
            return Optional.of(LOGBACK);
        }
        if (LOG4J2_NAME.matcher(name).matches()) {
            return Optional.of(LOG4J2);
        }
        if (lines.stream().anyMatch(line -> line.contains(LIQUIBASE_XML_ROOT))) {
            return Optional.of(LIQUIBASE_XML);
        }
        if (lines.stream().anyMatch(line -> line.contains("jmix.io/schema/ui/window"))) {
            return Optional.of(JMIX_SCREEN);
        }
        boolean mapper = false;
        for (String line : lines) {
            if (!mapper && !line.contains("<mapper")) {
                continue;
            }
            if (!mapper) {
                Matcher start = MYBATIS_MAPPER_ROOT.matcher(line);
                if (!start.find()) {
                    continue;
                }
                line = line.substring(start.end());
                mapper = true;
            }
            int end = line.indexOf('>');
            if (MYBATIS_NAMESPACE.matcher(end < 0 ? line : line.substring(0, end)).find()) {
                return Optional.of(MYBATIS_MAPPER);
            }
            if (end >= 0) {
                mapper = false;
            }
        }
        return Optional.empty();
    }

    private static Optional<TextFileType> ofYaml(Path path, String name, List<String> lines) {
        if (COMPOSE_NAME.matcher(name).matches()) {
            return Optional.of(COMPOSE);
        }
        if (GITLAB_CI_NAME.matcher(name).matches()) {
            return Optional.of(GITLAB_CI);
        }
        if (isGithubWorkflow(path)) {
            return Optional.of(GITHUB_WORKFLOW);
        }
        if (OpenApiFormat.yaml(lines)) {
            return Optional.of(OPENAPI);
        }
        if (lines.stream().anyMatch(line -> LIQUIBASE_YAML_ROOT.matcher(line).matches())) {
            return Optional.of(LIQUIBASE_YAML);
        }
        if (HELM_VALUES_NAME.matcher(name).matches() && isInHelmChart(path)) {
            return Optional.of(HELM_VALUES);
        }
        boolean isManifest = lines.stream().anyMatch(line -> KUBERNETES_API_VERSION.matcher(line).matches())
                && lines.stream().anyMatch(line -> KUBERNETES_KIND.matcher(line).matches());
        if (isManifest) {
            return Optional.of(KUBERNETES);
        }
        // Ключи в кавычках, общий отступ или компактный YAML вида {apiVersion: v1, kind: Pod, ...}.
        if (lines.stream().anyMatch(line -> line.contains("apiVersion"))
                && lines.stream().anyMatch(line -> line.contains("kind"))) {
            return YamlParser.parse(lines).filter(documents -> documents.stream()
                            .anyMatch(doc -> !doc.get("apiVersion").text().isBlank() && !doc.get("kind").text().isBlank()))
                    .map(documents -> KUBERNETES);
        }
        return Optional.empty();
    }

    // Рядом с файлом либо каталогом выше лежит Chart.yaml: chart/values.yaml, chart/ci/values-test.yaml
    private static boolean isInHelmChart(Path path) {
        Path directory = path.toAbsolutePath().getParent();
        for (int level = 0; level < 2 && directory != null; level++, directory = directory.getParent()) {
            Path current = directory;
            if (HELM_CHART_NAMES.stream().anyMatch(chart -> Files.isRegularFile(current.resolve(chart)))) {
                return true;
            }
        }
        return false;
    }

    // .github/workflows/build.yml
    private static boolean isGithubWorkflow(Path path) {
        Path parent = path.toAbsolutePath().getParent();
        if (parent == null || parent.getParent() == null || parent.getFileName() == null) {
            return false;
        }
        Path grandParent = parent.getParent().getFileName();
        return WORKFLOWS_DIRECTORY.equals(parent.getFileName().toString())
                && grandParent != null && GITHUB_DIRECTORY.equals(grandParent.toString());
    }

    private static String lowerName(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT);
    }
}
