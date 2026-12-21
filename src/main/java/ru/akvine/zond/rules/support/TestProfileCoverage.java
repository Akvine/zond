package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Профили теста, который импортирует фабрику конкретной фикстуры. */
public final class TestProfileCoverage {
    private static final Set<String> VALUE = Set.of("value");
    private static final Set<String> COMPONENTS = Set.of("Component", "Service", "Repository", "Configuration", "Controller");
    private final Map<ClassOrInterfaceDeclaration, List<ClassOrInterfaceDeclaration>> imports = new IdentityHashMap<>();
    private final Map<ClassOrInterfaceDeclaration, List<ClassOrInterfaceDeclaration>> factories = new IdentityHashMap<>();

    public TestProfileCoverage(List<SourceFile> files) {
        ProjectClasses classes = ProjectClasses.of(files);
        for (SourceFile file : files) {
            for (ClassOrInterfaceDeclaration type : file.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (!ExecutionSources.test(file) && !TestClasses.isTestClass(type)) {
                    continue;
                }
                Annotations.find(type, "Import")
                        .filter(annotation -> AnnotationOrigin.matches(annotation, "org.springframework.context.annotation"))
                        .ifPresent(annotation -> rememberImports(type, annotation, classes));
                for (MethodDeclaration method : type.getMethods()) {
                    if (Annotations.has(method, "Bean")) {
                        rememberFactory(type, method, classes);
                    }
                }
            }
        }
    }

    private void rememberImports(ClassOrInterfaceDeclaration test, AnnotationExpr annotation, ProjectClasses classes) {
        for (Expression value : AnnotationValues.expressions(annotation, VALUE)) {
            if (value instanceof ClassExpr literal && literal.getType().isClassOrInterfaceType()) {
                classes.resolve(literal.getType().asClassOrInterfaceType())
                        .ifPresent(config -> imports.computeIfAbsent(config, key -> new ArrayList<>()).add(test));
            }
        }
    }

    private void rememberFactory(ClassOrInterfaceDeclaration config, MethodDeclaration method, ProjectClasses classes) {
        for (ReturnStmt exit : method.findAll(ReturnStmt.class)) {
            if (exit.getExpression().orElse(null) instanceof ObjectCreationExpr creation
                    && Nodes.enclosingCallable(exit).orElse(null) == method) {
                classes.resolve(creation.getType())
                        .ifPresent(type -> factories.computeIfAbsent(type, key -> new ArrayList<>()).add(config));
            }
        }
    }

    public boolean covers(AnnotationExpr injection, Set<String> defining) {
        ClassOrInterfaceDeclaration owner = injection.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null || defining.isEmpty() || Annotations.hasAny(owner, COMPONENTS)) {
            return false;
        }
        if (TestClasses.isTestClass(owner)) {
            return active(owner, defining);
        }
        if (Annotations.has(owner, "TestConfiguration")) {
            return importedWithProfile(owner, defining);
        }
        List<ClassOrInterfaceDeclaration> configurations = factories.getOrDefault(owner, List.of());
        return !configurations.isEmpty() && configurations.stream().allMatch(config -> importedWithProfile(config, defining));
    }

    private boolean importedWithProfile(ClassOrInterfaceDeclaration config, Set<String> defining) {
        List<ClassOrInterfaceDeclaration> consumers = imports.getOrDefault(config, List.of());
        return Annotations.has(config, "TestConfiguration") && !consumers.isEmpty()
                && consumers.stream().allMatch(test -> active(test, defining));
    }

    private boolean active(ClassOrInterfaceDeclaration test, Set<String> defining) {
        return Annotations.find(test, "ActiveProfiles")
                .filter(annotation -> AnnotationOrigin.matches(annotation, "org.springframework.test.context"))
                .filter(annotation -> AnnotationValues.expressions(annotation, Set.of("resolver")).isEmpty())
                .map(annotation -> SpringConditions.values(annotation, "value", "profiles"))
                .stream().flatMap(List::stream).anyMatch(defining::contains);
    }
}
