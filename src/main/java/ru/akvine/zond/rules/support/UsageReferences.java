package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.SimpleName;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Привязывает ссылку к конкретному владельцу, когда это можно установить из исходника. */
public final class UsageReferences {
    private static final Set<String> REFLECTION = Set.of("getDeclaredMethod", "getMethod");
    private final ProjectClasses classes;

    public UsageReferences(ProjectClasses classes) {
        this.classes = classes;
    }

    public boolean pointsTo(Node reference, TypeDeclaration<?> target) {
        Node parent = reference.getParentNode().orElse(null);
        if (reference instanceof Name qualified) {
            // Обычный import ничего не запускает. У static import имя класса больше не встречается у вызова.
            Node top = qualified;
            while (top.getParentNode().orElse(null) instanceof Name next) {
                top = next;
            }
            if (top.getParentNode().orElse(null) instanceof ImportDeclaration imported) {
                return imported.isStatic() && qualified.asString().equals(target.getFullyQualifiedName().orElse(""));
            }
            return false;
        }
        if (!(reference instanceof SimpleName)) {
            return false;
        }
        if (parent instanceof ClassOrInterfaceType type) {
            Optional<ClassOrInterfaceDeclaration> resolved = classes.resolve(type);
            if (resolved.isPresent()) {
                return resolved.get() == target;
            }
        } else if (parent instanceof NameExpr name) {
            if (LocalTypes.findDeclaration(name).isPresent()) {
                return false;
            }
        } else if (parent instanceof FieldAccessExpr access) {
            String path = access.toString();
            return target.getFullyQualifiedName()
                    .map(full -> full.equals(path) || full.endsWith("." + path))
                    .orElse(false);
        } else {
            // Объявления других классов, локальные имена и вызовы одноимённых методов не используют тип.
            return false;
        }
        CompilationUnit unit = reference.findCompilationUnit().orElse(null);
        if (unit == null) {
            return true;
        }
        String simple = target.getNameAsString();
        for (ImportDeclaration imported : unit.getImports()) {
            if (!imported.isAsterisk() && imported.getName().getIdentifier().equals(simple)) {
                return target.getFullyQualifiedName().map(imported.getNameAsString()::equals).orElse(true);
            }
        }
        return true;
    }

    /**
     * Имя API, переданное фреймворку. Строки ответов, подписи тестов и ключи JSON
     * сами по себе не подтверждают вызов одноимённого метода приложения.
     */
    public static Optional<Expression> lookupName(MethodCallExpr call) {
        int position = switch (call.getNameAsString()) {
            case "getMethod", "getDeclaredMethod", "forName", "loadClass", "getBean",
                    "containsBean", "getDeclaredField", "getField" -> 0;
            case "invokeMethod", "invokeGetterMethod", "invokeSetterMethod", "findMethod",
                    "findStatic", "findVirtual", "findSpecial" -> 1;
            default -> -1;
        };
        if (position < 0 || call.getArguments().size() <= position) {
            return Optional.empty();
        }
        return Optional.of(call.getArgument(position));
    }

    public List<MethodDeclaration> reflection(StringLiteralExpr literal) {
        if (!(literal.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !REFLECTION.contains(call.getNameAsString()) || call.getArguments().isEmpty()
                || call.getArgument(0) != literal || !(call.getScope().orElse(null) instanceof ClassExpr owner)
                || !owner.getType().isClassOrInterfaceType()) {
            return List.of();
        }
        ClassOrInterfaceDeclaration type = classes.resolve(owner.getType().asClassOrInterfaceType()).orElse(null);
        if (type == null) {
            return List.of();
        }
        List<MethodDeclaration> named = type.getMethodsByName(literal.asString());
        List<MethodDeclaration> matching = named.stream().filter(method -> matchesSignature(method, call)).toList();
        return matching.isEmpty() ? named : matching;
    }

    public static boolean matchesSignature(MethodDeclaration method, MethodCallExpr call) {
        if (method.getParameters().size() != call.getArguments().size() - 1) {
            return false;
        }
        for (int i = 0; i < method.getParameters().size(); i++) {
            Expression argument = call.getArgument(i + 1);
            if (argument instanceof ClassExpr token
                    && !LocalTypes.typeName(token.getType()).equals(LocalTypes.typeName(method.getParameter(i).getType()))) {
                return false;
            }
        }
        return true;
    }
}
