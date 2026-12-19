package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.support.SpringConditions;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Применяем только однозначную конфигурацию приложения в том же корне ресурсов. */
public record LiquibaseFilters(Set<String> contexts, String labels, String database) {
    public static final LiquibaseFilters UNKNOWN = new LiquibaseFilters(Set.of(), "", "");
    private static final Pattern NAMES = Pattern.compile("[\\w.-]+(?:\\s*,\\s*[\\w.-]+)*");
    private static final Pattern JDBC = Pattern.compile("jdbc:([a-z0-9]+):.*");

    public record Selection(String contexts, String labels, String database) {
        public static final Selection NONE = new Selection("", "", "");
    }

    public static LiquibaseFilters of(List<ConfigFile> configs, Path migration) {
        List<ConfigFile> local = configs.stream()
                .filter(file -> file.path().getParent() != null && migration.startsWith(file.path().getParent()))
                .toList();
        if (local.isEmpty()) {
            return UNKNOWN;
        }
        // Тот же порядок профилей, групп, YAML-документов и настроек, что и у проверок Spring.
        SpringConditions settings = SpringConditions.resolve(new ScanContext(migration, List.of(), local, List.of()));
        String contexts = setting(settings, "spring.liquibase.contexts", "jmix.liquibase.contexts");
        String labels = setting(settings, "spring.liquibase.label-filter", "spring.liquibase.labels");
        String url = settings.rawSetting("spring.liquibase.url")
                .or(() -> settings.rawSetting("spring.datasource.url"))
                .or(() -> settings.rawSetting("spring.datasource.jdbc-url")).orElse("");
        Matcher jdbc = JDBC.matcher(url.toLowerCase(Locale.ROOT));
        String database = jdbc.matches() ? switch (jdbc.group(1)) {
            case "postgresql", "oracle", "mysql", "mariadb", "h2", "hsqldb", "db2", "sqlite", "derby" -> jdbc.group(1);
            case "sqlserver" -> "mssql";
            default -> "";
        } : "";
        return new LiquibaseFilters(names(contexts), labels, database);
    }

    public static String setting(SpringConditions settings, String key, String alias) {
        Optional<String> value = settings.setting(key).or(() -> settings.setting(alias));
        if (value.isPresent()) {
            return value.get().strip().toLowerCase(Locale.ROOT);
        }
        List<String> indexed = new ArrayList<>();
        for (int index = 0; index < 128; index++) {
            Optional<String> item = settings.setting(key + "[" + index + "]");
            if (item.isEmpty()) {
                return String.join(",", indexed);
            }
            indexed.add(item.get().strip().toLowerCase(Locale.ROOT));
        }
        return "";
    }

    public static Set<String> names(String raw) {
        if (raw.length() > 1024 || !NAMES.matcher(raw).matches()) {
            return Set.of();
        }
        return Set.copyOf(List.of(raw.split("\\s*,\\s*")));
    }

    public boolean excludes(Selection selection) {
        if (excludesContext(selection.contexts()) || excludesDatabase(selection.database())) {
            return true;
        }
        // У label-filter выражение задаётся при запуске, метки перечислены у changeSet.
        if (labels.isBlank()) {
            return false;
        }
        String declared = selection.labels();
        if (declared.isBlank()) {
            return labels.startsWith("@") && labels.substring(1).matches("[\\w.-]+");
        }
        Set<String> assigned = names(declared);
        return !assigned.isEmpty() && Expression.rejects(labels, assigned);
    }

    public boolean excludesContext(String expression) {
        return !contexts.isEmpty() && Expression.rejects(expression, contexts);
    }

    public boolean excludesDatabase(String filter) {
        if (filter.equals("none")) {
            return true;
        }
        if (filter.isBlank() || database.isEmpty() || filter.contains("$")) {
            return false;
        }
        boolean positive = false;
        boolean matched = false;
        for (String token : filter.split(",")) {
            String name = token.trim();
            if (!name.matches("!?[a-z0-9_-]+")) {
                return false;
            }
            if (name.equals("!" + database)) {
                return true;
            }
            if (!name.startsWith("!")) {
                positive = true;
                matched |= database.equals(name) || name.equals("all");
            }
        }
        return positive && !matched;
    }

    /** Запятая разделяет группы OR. При неизвестном синтаксисе сохраняем обе возможности. */
    public static final class Expression {
        private static final Pattern TOKEN = Pattern.compile("\\s*(@?[\\w.-]+|[!(),])");
        private static final int MAX_TOKENS = 128;
        private final List<String> tokens = new ArrayList<>();
        private final Set<String> names;
        private int current;
        private boolean valid = true;

        public Expression(Set<String> names) {
            this.names = names;
        }

        public static boolean rejects(String expression, Set<String> names) {
            if (expression.isBlank() || expression.length() > 2048) {
                return false;
            }
            Expression parser = new Expression(names);
            Matcher token = TOKEN.matcher(expression.strip().toLowerCase(Locale.ROOT));
            int end = 0;
            while (token.find()) {
                if (token.start() != end || parser.tokens.size() == MAX_TOKENS) {
                    return false;
                }
                parser.tokens.add(token.group(1));
                end = token.end();
            }
            boolean selected = parser.or();
            return !selected && parser.valid && parser.current == parser.tokens.size() && end == expression.strip().length();
        }

        public boolean take(String token) {
            if (current < tokens.size() && tokens.get(current).equals(token)) {
                current++;
                return true;
            }
            return false;
        }

        public boolean or() {
            boolean result = and();
            while (take("or") || take(",")) {
                result |= and();
            }
            return result;
        }

        public boolean and() {
            boolean result = factor();
            while (take("and")) {
                result &= factor();
            }
            return result;
        }

        public boolean factor() {
            if (take("!")) {
                return !factor();
            }
            if (take("(")) {
                boolean result = or();
                valid &= take(")");
                return result;
            }
            if (current >= tokens.size()) {
                valid = false;
                return false;
            }
            String name = tokens.get(current++);
            if (name.equals("and") || name.equals("or") || name.equals(")") || name.equals(",")) {
                valid = false;
            }
            return names.contains(name.startsWith("@") ? name.substring(1) : name);
        }
    }
}
