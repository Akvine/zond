package ru.akvine.zond.rules.files;

import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.QueryConstants;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** SpringProperties читает свой файл в корне classpath и системные свойства JVM. */
public final class SpringJdbcMetadataSettings {
    private static final String PROPERTY = "spring.jdbc.getParameterType.ignore";
    private static final String SPRING = "org.springframework.core.SpringProperties";
    private static final Pattern JVM_OPTION = Pattern.compile(
            "(?:^|[\\s='\"\\[])-D" + Pattern.quote(PROPERTY) + "=((?i:true|false))(?=$|[\\s,'\"\\]])");
    private final List<Setting> settings = new ArrayList<>();
    private final Modules modules;

    public record Setting(Path file, boolean ignore) {
    }

    public SpringJdbcMetadataSettings(ScanContext context, Modules modules) {
        this.modules = modules;
        for (TextFile file : context.textFiles()) {
            if (TestPaths.isTest(file.path())) {
                continue;
            }
            if (file.type() == TextFileType.SPRING_PROPERTIES && atClasspathRoot(file.path(), context.root())) {
                readProperties(file);
            } else if (TextFiles.isDockerfile(file) || TextFiles.isCompose(file)
                    || TextFiles.isKubernetes(file) || TextFiles.isHelmValues(file)) {
                readOptions(file);
            }
        }
        for (SourceFile source : context.sources()) {
            if (!TestPaths.isTest(source.path())) {
                for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                    setting(call).ifPresent(value -> settings.add(new Setting(source.path(), value)));
                }
            }
        }
    }

    public Optional<Boolean> ignore(Path application) {
        boolean enabled = false;
        for (Setting setting : settings) {
            if (modules.areSeparate(setting.file(), application)) {
                continue;
            }
            if (!setting.ignore()) {
                return Optional.of(false);
            }
            enabled = true;
        }
        return enabled ? Optional.of(true) : Optional.empty();
    }

    private boolean atClasspathRoot(Path file, Path root) {
        Path directory = file.toAbsolutePath().normalize().getParent();
        return directory != null && (directory.endsWith(Path.of("main", "resources"))
                || directory.equals(root.toAbsolutePath().normalize()));
    }

    private void readProperties(TextFile file) {
        TextFiles.properties(file.lines()).stream().filter(entry -> entry.key().equals(PROPERTY))
                .reduce((first, last) -> last)
                .ifPresent(entry -> settings.add(new Setting(file.path(), Boolean.parseBoolean(entry.value()))));
    }

    private void readOptions(TextFile file) {
        for (String line : file.lines()) {
            if (!line.contains(PROPERTY)) {
                continue;
            }
            int comment = line.indexOf('#');
            Matcher option = JVM_OPTION.matcher(comment < 0 ? line : line.substring(0, comment));
            while (option.find()) {
                settings.add(new Setting(file.path(), Boolean.parseBoolean(option.group(1))));
            }
        }
    }

    private Optional<Boolean> setting(MethodCallExpr call) {
        String method = call.getNameAsString();
        boolean flag = "setFlag".equals(method) && call.getArguments().size() == 1;
        boolean property = "setProperty".equals(method) && call.getArguments().size() == 2;
        if ((!flag && !property) || new QueryConstants().resolve(call.getArgument(0)).filter(PROPERTY::equals).isEmpty()
                || call.findAncestor(IfStmt.class).isPresent()) {
            return Optional.empty();
        }
        if (!MethodCalls.isStaticCallOn(call, SPRING)
                && !(property && MethodCalls.isStaticCallOn(call, "java.lang.System"))) {
            return Optional.empty();
        }
        return flag ? Optional.of(true) : new QueryConstants().resolve(call.getArgument(1)).map(Boolean::parseBoolean);
    }
}
