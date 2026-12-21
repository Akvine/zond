package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DynamicPropertyKeys;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.StringLiterals;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Отделяет параметры тестового кода и ресурсы, загружаемые через Properties, от профилей Spring. */
public final class ProfileReaders {
    private static final Pattern PARTS = Pattern.compile("[,|&()\\s]+");
    private static final Set<String> READS = Set.of("getRequiredProperty", "getProperty");
    private final Set<String> tests = new HashSet<>();
    private final Set<String> main = new HashSet<>();
    private final Set<String> active = new HashSet<>();
    private final List<DynamicPropertyKeys> paths = new ArrayList<>();
    private final Set<String> fixed = new HashSet<>();

    public ProfileReaders(ScanContext context) {
        ProjectClasses classes = ProjectClasses.of(context.sources());
        for (ConfigFile file : context.configFiles()) {
            for (ConfigProperty property : file.properties()) {
                if (property.key().startsWith("spring.profiles.") || property.key().equals("spring.config.activate.on-profile")) {
                    profiles(property.value());
                }
            }
        }
        for (SourceFile source : context.sources()) {
            Set<String> destination = TestPaths.isTest(source.path()) ? tests : main;
            for (StringLiterals.LiteralText literal : StringLiterals.findComplete(source.unit())) {
                String text = literal.text();
                if (text.startsWith("${")) {
                    text = text.substring(2).split("[:}]", 2)[0];
                }
                if (!text.isEmpty() && text.length() <= 256 && !text.contains(" ")) {
                    destination.add(ConfigKeys.normalize(text));
                }
            }
            for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
                if (Set.of("ActiveProfiles", "Profile").contains(annotation.getName().getIdentifier())) {
                    AnnotationValues.keys(annotation, Set.of("value", "profiles"), classes).forEach(this::profiles);
                }
            }
            for (MethodCallExpr load : source.nodesOf(MethodCallExpr.class)) {
                if (load.getNameAsString().equals("load")
                        && load.getScope().filter(scope -> LibraryTypes.matches(scope, Set.of("Properties"))).isPresent()) {
                    load.getArguments().forEach(argument -> collect(argument, classes, 2));
                }
            }
        }
    }

    private void profiles(String text) {
        for (String name : PARTS.split(text)) {
            if (!name.isBlank()) {
                active.add(name);
            }
        }
    }

    private void collect(Expression input, ProjectClasses classes, int depth) {
        for (MethodCallExpr read : input.findAll(MethodCallExpr.class)) {
            if (READS.contains(read.getNameAsString()) && !read.getArguments().isEmpty()) {
                DynamicPropertyKeys.read(read, classes).ifPresent(paths::add);
                AnnotationValues.text(read.getArgument(0), classes).map(ConfigKeys::normalize).ifPresent(fixed::add);
            }
        }
        if (depth == 0) {
            return;
        }
        for (NameExpr name : input.findAll(NameExpr.class)) {
            if (LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator variable
                    && !ConstantValues.isReassigned(variable)) {
                variable.getInitializer().ifPresent(value -> collect(value, classes, depth - 1));
            }
        }
    }

    public boolean testOnly(String profile, String key) {
        String normalized = ConfigKeys.normalize(key);
        return (profile.equals("test") || profile.startsWith("test-"))
                && tests.contains(normalized) && !main.contains(normalized);
    }

    public boolean separateResource(ConfigFile file, List<ConfigFile> group) {
        String profile = ConfigKeys.profile(file.path());
        if (profile.isEmpty() || active.contains(profile) || paths.isEmpty() && fixed.isEmpty()) {
            return false;
        }
        String resource = file.path().getFileName().toString();
        for (ConfigFile owner : group) {
            for (ConfigProperty property : owner.properties()) {
                if (property.value().equals("classpath:" + resource)
                        || property.value().equals("classpath:/" + resource)) {
                    String key = ConfigKeys.normalize(property.key());
                    if (fixed.contains(key) || paths.stream().anyMatch(pattern -> pattern.matches(key))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
