package ru.akvine.zond.rules.support.architecture;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ReferencedImports;
import ru.akvine.zond.rules.support.architecture.ProjectTypeUses.Declaration;
import ru.akvine.zond.rules.support.architecture.ProjectTypeUses.Use;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Выбирает тип по обращению в теле Java-кода. Сам импорт зависимости не создаёт. */
public final class FileTypeUses {
    private final SourceFile file;
    private final String pack;
    private final ProjectTypeUses.View view;
    private final ReferencedImports imports;
    private final Map<String, Use> uses = new LinkedHashMap<>();

    public FileTypeUses(SourceFile file, Map<String, Declaration> index, ProjectTypeUses.View view) {
        this.view = view;
        this.file = file;
        pack = ProjectTypeUses.packageName(file);
        imports = new ReferencedImports(file, index);
    }

    public List<Use> collect() {
        for (ClassOrInterfaceType type : file.nodesOf(ClassOrInterfaceType.class)) {
            if (type.getParentNode().filter(ClassOrInterfaceType.class::isInstance)
                    .map(ClassOrInterfaceType.class::cast).flatMap(ClassOrInterfaceType::getScope)
                    .filter(scope -> scope == type).isEmpty()) {
                add(resolve(type.getNameWithScope()), type);
            }
        }
        for (AnnotationExpr annotation : file.nodesOf(AnnotationExpr.class)) {
            add(resolve(annotation.getNameAsString()), annotation);
        }
        for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
            if (call.getScope().isPresent()) {
                add(receiver(call.getScope().get()), call);
            } else if (imports.hasStaticImports() && !localMethod(call)) {
                add(imports.staticImport(call.getNameAsString(), true), call);
            }
        }
        for (MethodReferenceExpr reference : file.nodesOf(MethodReferenceExpr.class)) {
            add(receiver(reference.getScope()), reference);
        }
        for (FieldAccessExpr access : file.nodesOf(FieldAccessExpr.class)) {
            Declaration owner = receiver(access.getScope());
            if (owner != null && !constant(owner, access.getNameAsString())) {
                add(owner, access);
            }
        }
        if (imports.hasStaticImports()) {
            for (NameExpr name : file.nodesOf(NameExpr.class)) {
                Declaration owner = imports.staticImport(name.getNameAsString(), false);
                if (owner != null && LocalTypes.findDeclaration(name, name.getNameAsString()).isEmpty()
                        && !constant(owner, name.getNameAsString())) {
                    add(owner, name);
                }
            }
        }
        return List.copyOf(uses.values());
    }

    private boolean localMethod(MethodCallExpr call) {
        return file.unit().getTypes().stream()
                .flatMap(type -> type.getMethodsByName(call.getNameAsString()).stream())
                .anyMatch(method -> method.getParameters().size() == call.getArguments().size());
    }

    private void add(Declaration target, Node site) {
        if (target != null && !target.pack().equals(pack)) {
            uses.putIfAbsent(target.name(), new Use(target, site));
        }
    }

    public Declaration resolve(String name) {
        return imports.resolve(name);
    }

    private Declaration receiver(Expression scope) {
        if (!scope.isNameExpr() && !scope.isFieldAccessExpr()) {
            return null;
        }
        Expression base = scope;
        while (base.isFieldAccessExpr()) {
            base = base.asFieldAccessExpr().getScope();
        }
        if (!base.isNameExpr()) {
            return null;
        }
        String name = base.asNameExpr().getNameAsString();
        Declaration owner = resolve(scope.isNameExpr() ? name : scope.toString());
        if (owner == null || LocalTypes.findDeclaration(scope, name).isPresent()) {
            return null;
        }
        return owner;
    }

    private boolean constant(Declaration owner, String name) {
        if (view == ProjectTypeUses.View.SOURCE) {
            return false;
        }
        return owner.type().getFieldByName(name)
                .filter(field -> field.isStatic() && field.isFinal() || owner.type().isClassOrInterfaceDeclaration()
                        && owner.type().asClassOrInterfaceDeclaration().isInterface())
                .stream().flatMap(field -> field.getVariables().stream())
                .filter(variable -> variable.getNameAsString().equals(name)
                        && (variable.getType().isPrimitiveType() || variable.getTypeAsString().equals("String")))
                .flatMap(variable -> variable.getInitializer().stream())
                .anyMatch(Expression::isLiteralExpr);
    }
}
