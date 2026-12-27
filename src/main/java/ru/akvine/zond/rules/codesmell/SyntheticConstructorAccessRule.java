package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.JavaVersions;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class SyntheticConstructorAccessRule extends AbstractContextRule {
    private static final RuleParameter TARGET_RELEASE = new RuleParameter("target-release", 0,
            "Целевая версия байткода. При 0 требуется явно заданный target или release в сборке");

    @Override
    public List<RuleParameter> parameters() {
        return List.of(TARGET_RELEASE);
    }

    @Override
    public String code() {
        return RuleCodes.SYNTHETIC_CONSTRUCTOR_ACCESS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет доступ к закрытому конструктору из вложенного класса при компиляции до Java 11";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    @Override
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        int configured = value(TARGET_RELEASE);
        if (configured < 0 || configured >= 11) {
            return List.of();
        }
        JavaVersions versions = JavaVersions.of(context);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : context.sources()) {
            int target = configured == 0 ? versions.forSource(source.path()).explicitTarget() : configured;
            if (target > 0 && target < 11) {
                violations.addAll(checkLegacyTarget(source, target));
            }
        }
        return violations;
    }

    public Map<Path, Integer> moduleReleases(List<TextFile> files) {
        return new JavaVersions(files).explicitTargets();
    }

    public int explicitTarget(String build, boolean maven) {
        TextFile file = new TextFile(Path.of(maven ? "pom.xml" : "build.gradle"), build.lines().toList(),
                maven ? TextFileType.POM : TextFileType.GRADLE);
        return new JavaVersions(List.of(file)).build(file).explicitTarget();
    }

    public int findRelease(Path source, Map<Path, Integer> releases) {
        for (Path dir = source.toAbsolutePath().normalize().getParent(); dir != null; dir = dir.getParent()) {
            Integer release = releases.get(dir);
            if (release != null) {
                return release;
            }
        }
        return 0;
    }

    public List<Violation> checkLegacyTarget(SourceFile source, int target) {
        Map<String, ConstructorDeclaration> constructors = new HashMap<>();
        for (ConstructorDeclaration constructor : source.nodesOf(ConstructorDeclaration.class)) {
            if (constructor.isPrivate() && constructor.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                    && owner.getConstructors().size() == 1
                    && constructor.getParameters().stream().noneMatch(parameter -> parameter.isVarArgs())) {
                constructors.put(owner.getNameAsString(), constructor);
            }
        }
        if (constructors.isEmpty()) {
            return List.of();
        }
        Set<String> names = new HashSet<>();
        for (TypeDeclaration<?> type : source.nodesOf(TypeDeclaration.class)) {
            if (!names.add(type.getNameAsString())) {
                constructors.remove(type.getNameAsString());
            }
        }
        List<Violation> violations = new ArrayList<>();
        for (ObjectCreationExpr call : source.nodesOf(ObjectCreationExpr.class)) {
            String name = call.getType().getNameAsString();
            ConstructorDeclaration constructor = constructors.get(name);
            if (constructor != null && isNestedAccess(call, constructor)) {
                violations.add(violation(source, constructor.getName(), "При компиляции для Java " + target
                        + " доступ к private-конструктору '" + name + "' из другого класса внутри того же типа "
                        + "может потребовать синтетический конструктор. Учитывайте это при анализе байткода. "
                        + "Видимость конструктора можно сохранить"));
                constructors.remove(name);
            }
        }
        return violations;
    }

    public boolean isNestedAccess(ObjectCreationExpr call, ConstructorDeclaration constructor) {
        if (call.getArguments().size() != constructor.getParameters().size()
                || call.getType().getScope().isPresent() || call.getScope().isPresent()
                || call.getAnonymousClassBody().isPresent()) {
            return false;
        }
        TypeDeclaration<?> caller = enclosingType(call);
        TypeDeclaration<?> owner = enclosingType(constructor);
        return caller != null && owner != null && owner != caller
                && (owner.isAncestorOf(caller) || caller.isAncestorOf(owner));
    }

    public TypeDeclaration<?> enclosingType(Node node) {
        for (Node parent = node.getParentNode().orElse(null); parent != null; parent = parent.getParentNode().orElse(null)) {
            if (parent instanceof TypeDeclaration<?> declaration) {
                return declaration;
            }
        }
        return null;
    }
}
