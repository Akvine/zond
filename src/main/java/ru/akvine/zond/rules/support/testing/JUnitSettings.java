package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.GradleLibrary;
import ru.akvine.zond.parsers.GradleScript;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.rules.files.MavenPoms;
import ru.akvine.zond.rules.files.TextFiles;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LibrarySymbols;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Параметры запуска в пределах модуля. При противоречивых версиях не делаем выводов о старом API. */
public record JUnitSettings(boolean sharedByDefault, boolean legacyProviders) {
    private static final String LIFECYCLE = "junit.jupiter.testinstance.lifecycle.default";
    private static final String PER_CLASS = "PER_CLASS";
    private static final Set<String> INSTANCE = Set.of("TestInstance");
    private static final Set<String> VALUE = Set.of("value");
    private static final Set<String> ARTIFACTS =
            Set.of("junit-jupiter", "junit-jupiter-params", "junit-jupiter-engine", "junit-jupiter-api");
    private static final Pattern OLD = Pattern.compile("5\\.[0-8](?:\\.\\d+)?");
    private static final Pattern MODE = Pattern.compile(
            "(?i)junit\\.jupiter\\.testinstance\\.lifecycle\\.default[\\s'\",=:>]+per_class\\b");

    public static JUnitSettings read(ScanContext context) {
        Set<String> versions = new HashSet<>();
        boolean shared = false;
        for (TextFile file : context.textFiles()) {
            if (file.type() == TextFileType.JUNIT_PROPERTIES) {
                String mode = "";
                for (TextFiles.Entry entry : TextFiles.properties(file.lines())) {
                    if (entry.key().equals(LIFECYCLE)) {
                        mode = entry.value();
                    }
                }
                shared |= PER_CLASS.equalsIgnoreCase(mode.trim());
            } else if (file.type() == TextFileType.GRADLE) {
                Map<String, String> variables = new HashMap<>();
                for (GradleScript.Statement statement : GradleScript.read(file.lines())) {
                    statement.readVariable(variables);
                    shared |= MODE.matcher(statement.text()).find();
                    GradleLibrary.parse(statement.text(), variables)
                            .filter(library -> junit(library.group(), library.artifact()))
                            .map(GradleLibrary::version).filter(version -> !version.isBlank()).ifPresent(versions::add);
                }
            } else if (file.type() == TextFileType.POM) {
                MavenPoms.Model model = MavenPoms.of(context).model(file).orElse(null);
                if (model != null) {
                    shared |= maven(model, versions);
                }
            }
        }
        return new JUnitSettings(shared, !versions.isEmpty() && versions.stream().allMatch(v -> OLD.matcher(v).matches()));
    }

    private static boolean maven(MavenPoms.Model model, Set<String> versions) {
        boolean shared = false;
        for (XmlElement project : model.lineage()) {
            for (XmlElement group : project.children("dependencies")) {
                dependencies(model, group, versions);
            }
            project.child("dependencyManagement").flatMap(managed -> managed.child("dependencies"))
                    .ifPresent(group -> dependencies(model, group, versions));
            for (XmlElement option : project.descendants("configurationParameters")) {
                shared |= MODE.matcher(model.resolve(option.text())).find();
            }
            for (XmlElement property : project.descendants(LIFECYCLE)) {
                shared |= PER_CLASS.equalsIgnoreCase(model.resolve(property.text()).trim());
            }
        }
        return shared;
    }

    private static void dependencies(MavenPoms.Model model, XmlElement group, Set<String> versions) {
        for (XmlElement entry : group.children("dependency")) {
            if (junit(model.resolve(entry.childText("groupId")), model.resolve(entry.childText("artifactId")))) {
                String number = model.resolve(entry.childText("version"));
                if (!number.isBlank()) {
                    versions.add(number);
                }
            }
        }
    }

    private static boolean junit(String group, String artifact) {
        return "org.junit.jupiter".equals(group) && ARTIFACTS.contains(artifact)
                || "org.junit".equals(group) && "junit-bom".equals(artifact);
    }

    public boolean shared(TypeDeclaration<?> owner) {
        AnnotationExpr tag = Annotations.findEffective(owner, INSTANCE).orElse(null);
        if (tag == null) {
            for (TypeDeclaration<?> parent : ProjectDeclarations.of(owner).ancestors(owner)) {
                tag = Annotations.findEffective(parent, INSTANCE).orElse(null);
                if (tag != null) {
                    break;
                }
            }
        }
        if (tag == null) {
            return sharedByDefault;
        }
        List<Expression> values = AnnotationValues.expressions(tag, VALUE);
        return values.size() == 1 && PER_CLASS.equals(LibrarySymbols.constantName(values.getFirst()));
    }
}
