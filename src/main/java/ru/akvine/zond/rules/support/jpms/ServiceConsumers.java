package ru.akvine.zond.rules.support.jpms;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.jpms.ModuleChecks.Kind;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** ServiceLoader проверяет разрешение именно у модуля вызывающего класса. */
public final class ServiceConsumers {
    private static final String LOADER = "java.util.ServiceLoader";
    private static final String LOAD = "load";
    private static final String INSTALLED = "loadInstalled";

    private ServiceConsumers() {
    }

    public static void consumers(ModuleChecks checks, NamedModule module, Set<String> declared) {
        for (SourceFile source : module.sources()) {
            List<MethodCallExpr> registrations = new ArrayList<>();
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (call.getNameAsString().equals("addUses") && call.getArguments().size() == 1) {
                    NamedModule target = owner(checks.names(), source.unit(), call);
                    if (target != null) {
                        registrations.add(call);
                        if (target != module) {
                            checks.add(Kind.FOREIGN_USES, source, call, "Код модуля " + module.name()
                                    + " вызывает addUses у модуля " + target.name()
                                    + ". Зарегистрируйте сервис у вызывающего модуля.");
                        }
                    }
                }
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!load(checks.names(), source.unit(), call)) {
                    continue;
                }
                String service = requested(checks.names(), source.unit(), call);
                if (service.isBlank() || declared.contains(service)
                        || registered(checks.names(), source, call, service, registrations)) {
                    continue;
                }
                checks.add(Kind.LOADER, source, call, "В модуле " + module.name()
                        + " не найдено разрешение на загрузку " + service
                        + ". Проверьте uses в module-info.java и регистрацию через Module.addUses.");
            }
        }
    }

    private static boolean load(NamedModules names, CompilationUnit unit, MethodCallExpr call) {
        String name = call.getNameAsString();
        int count = call.getArguments().size();
        if (!(name.equals(LOAD) && (count == 1 || count == 2) || name.equals(INSTALLED) && count == 1)) {
            return false;
        }
        Expression scope = call.getScope().orElse(null);
        if (scope == null) {
            if (unit.getTypes().stream().anyMatch(type -> !type.getMethodsByName(name).isEmpty())) {
                return false;
            }
            return unit.getImports().stream().filter(ImportDeclaration::isStatic)
                    .anyMatch(entry -> entry.isAsterisk() ? entry.getNameAsString().equals(LOADER)
                            : entry.getNameAsString().equals(LOADER + "." + name));
        }
        if (!scope.isNameExpr() && !scope.isFieldAccessExpr()) {
            return false;
        }
        String qualifier = scope.toString();
        if (qualifier.equals(LOADER)) {
            return true;
        }
        if (!qualifier.equals("ServiceLoader") || LocalTypes.findDeclaration(scope).isPresent()) {
            return false;
        }
        String resolved = names.resolve(qualifier, unit);
        if (!resolved.equals(qualifier)) {
            return resolved.equals(LOADER);
        }
        return unit.getImports().stream().anyMatch(entry -> !entry.isStatic() && entry.isAsterisk()
                && entry.getNameAsString().equals("java.util"));
    }

    private static String requested(NamedModules names, CompilationUnit unit, MethodCallExpr call) {
        for (Expression argument : call.getArguments()) {
            String name = literal(names, unit, argument);
            if (!name.isEmpty()) {
                return name;
            }
        }
        return "";
    }

    private static String literal(NamedModules names, CompilationUnit unit, Expression expression) {
        Expression value = ModuleValues.resolve(expression);
        if (value instanceof ClassExpr literal && literal.getType().isClassOrInterfaceType()) {
            String name = names.resolve(literal.getType().asClassOrInterfaceType().getNameWithScope(), unit);
            if (name.contains(".")) {
                return name;
            }
        }
        return "";
    }

    private static NamedModule owner(NamedModules names, CompilationUnit unit, MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return null;
        }
        Expression receiver = ModuleValues.resolve(call.getScope().get());
        if (receiver instanceof MethodCallExpr lookup && lookup.getNameAsString().equals("getModule")
                && lookup.getArguments().isEmpty() && lookup.getScope().isPresent()) {
            String type = literal(names, unit, lookup.getScope().get());
            TypeDeclaration<?> declaration = names.declaration(type);
            return declaration == null ? null : names.owner(declaration);
        }
        return null;
    }

    private static boolean registered(NamedModules names, SourceFile source, MethodCallExpr call,
                                      String service, List<MethodCallExpr> registrations) {
        for (MethodCallExpr registration : registrations) {
            if (!literal(names, source.unit(), registration.getArgument(0)).equals(service)) {
                continue;
            }
            if (precedes(registration, call) || invokesBefore(source, registration, call)) {
                // Регистрация либо состоялась, либо уже выдана первичная ошибка изменения чужого модуля.
                return true;
            }
        }
        return false;
    }

    private static boolean invokesBefore(SourceFile source, MethodCallExpr registration, MethodCallExpr call) {
        Node parent = registration.getParentNode().orElse(null);
        if (!(parent instanceof ExpressionStmt statement)
                || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)
                || !(block.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || block.getStatements().size() != 1) {
            return false;
        }
        for (MethodCallExpr invocation : source.nodesOf(MethodCallExpr.class)) {
            if (invocation.getNameAsString().equals(method.getNameAsString()) && precedes(invocation, call)
                    && ModuleValues.helper(invocation).orElse(null) == method) {
                return true;
            }
        }
        return false;
    }

    private static boolean precedes(MethodCallExpr registration, MethodCallExpr call) {
        Node parent = registration.getParentNode().orElse(null);
        if (!(parent instanceof ExpressionStmt statement)
                || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        if (block.getParentNode().orElse(null) instanceof InitializerDeclaration init && init.isStatic()
                && init.getParentNode().map(owner -> owner.isAncestorOf(call)).orElse(false)) {
            return true;
        }
        return block.isAncestorOf(call) && registration.getEnd().isPresent() && call.getBegin().isPresent()
                && registration.getEnd().get().isBefore(call.getBegin().get());
    }
}
