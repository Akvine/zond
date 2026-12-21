package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PropertyAccess;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Один локальный разбор входного значения. Вызов сервиса до или после разбора отменяет исключение из правила. */
public final class ValidationConversions {
    private static final Set<String> NORMALIZATION = Set.of("trim", "strip", "toUpperCase", "toLowerCase");
    private static final Set<String> LOOKUPS = Set.of("from", "fromString", "getByValue", "safeValueOf", "parse", "of");

    private ValidationConversions() {
    }

    public static boolean translatesEnum(CatchClause clause, String created) {
        if (!created.equals("ValidationException")) {
            return false;
        }
        MethodCallExpr call = conversion(clause).orElse(null);
        if (call == null || call.getScope().isEmpty() || LocalTypes.findDeclaration(call.getScope().get()).isPresent()) {
            return false;
        }
        String owner = call.getScope().get().toString();
        if (!(ProjectDeclarations.of(call).find(owner, call).orElse(null) instanceof EnumDeclaration enumeration)) {
            return false;
        }
        String method = call.getNameAsString();
        if (method.equals("valueOf") && enumeration.getMethodsByName(method).isEmpty()) {
            return true;
        }
        List<MethodDeclaration> candidates = enumeration.getMethodsByName(method);
        if (!LOOKUPS.contains(method) || candidates.size() != 1) {
            return false;
        }
        MethodDeclaration lookup = candidates.getFirst();
        return lookup.isStatic() && lookup.getParameters().size() == 1
                && LocalTypes.typeName(lookup.getType()).equals(enumeration.getNameAsString())
                && lookup.getBody().isPresent() && !lookup.findAll(ThrowStmt.class).isEmpty()
                && lookup.findAll(ObjectCreationExpr.class).stream()
                        .allMatch(value -> value.getParentNode().orElse(null) instanceof ThrowStmt)
                && lookup.findAll(MethodCallExpr.class).stream().allMatch(site -> local(site, enumeration));
    }

    public static Optional<MethodCallExpr> conversion(CatchClause clause) {
        if (!(clause.getParentNode().orElse(null) instanceof TryStmt attempt)
                || !attempt.getResources().isEmpty() || attempt.getTryBlock().getStatements().size() != 1) {
            return Optional.empty();
        }
        Statement only = attempt.getTryBlock().getStatement(0);
        Expression expression = only.toReturnStmt().flatMap(statement -> statement.getExpression())
                .orElseGet(() -> only.toExpressionStmt().map(statement -> statement.getExpression()).orElse(null));
        if (expression instanceof AssignExpr assignment && assignment.getTarget().isNameExpr()) {
            expression = assignment.getValue();
        }
        if (!(expression instanceof MethodCallExpr call) || call.getArguments().size() != 1
                || call.getScope().filter(scope -> scope.isMethodCallExpr() || scope.isObjectCreationExpr()).isPresent()) {
            return Optional.empty();
        }
        Expression input = Nodes.unwrap(call.getArgument(0));
        while (input instanceof MethodCallExpr step && NORMALIZATION.contains(step.getNameAsString())
                && step.getScope().isPresent() && step.getArguments().isEmpty()) {
            input = Nodes.unwrap(step.getScope().get());
        }
        if (input.isNameExpr() || input.isStringLiteralExpr()) {
            return Optional.of(call);
        }
        if (input instanceof MethodCallExpr getter && getter.getScope().filter(Expression::isNameExpr).isPresent()) {
            String name = PropertyAccess.readProperty(getter).orElse(null);
            if (name != null && LocalTypes.typeOf(getter.getScope().get())
                    .flatMap(type -> ProjectDeclarations.of(getter).find(type, getter))
                    .filter(ClassOrInterfaceDeclaration.class::isInstance)
                    .map(ClassOrInterfaceDeclaration.class::cast)
                    .filter(owner -> DirectProperties.directGetter(owner, name, getter.getNameAsString())).isPresent()) {
                return Optional.of(call);
            }
        }
        return Optional.empty();
    }

    private static boolean local(MethodCallExpr site, EnumDeclaration enumeration) {
        String method = site.getNameAsString();
        if (NORMALIZATION.contains(method) || method.equals("equals") || method.equals("getSimpleName")
                || method.equals("values") && site.getScope().isEmpty()) {
            return true;
        }
        if (method.equals("format") && MethodCalls.isStaticCallOn(site, "java.lang.String")
                || method.equals("isBlank") && (MethodCalls.isStaticCallOn(site, "org.apache.commons.lang3.StringUtils")
                || MethodCalls.isStaticCallOn(site, "io.micrometer.common.util.StringUtils"))) {
            return true;
        }
        if (method.startsWith("get") && method.length() > 3 && site.getArguments().isEmpty()
                && site.getScope().flatMap(LocalTypes::typeOf).filter(enumeration.getNameAsString()::equals).isPresent()
                && Annotations.has(enumeration, "Getter") && enumeration.getMethodsByName(method).isEmpty()) {
            return true;
        }
        if (!method.equals("isNotNull") || site.getScope().isEmpty()) {
            return false;
        }
        TypeDeclaration<?> guard = ProjectDeclarations.of(site).find(site.getScope().get().toString(), site).orElse(null);
        if (guard == null || guard.getMethodsByName(method).size() != 1) {
            return false;
        }
        MethodDeclaration check = guard.getMethodsByName(method).getFirst();
        return check.getBody().isPresent() && check.findAll(MethodCallExpr.class).isEmpty()
                && check.findAll(ThrowStmt.class).size() == 1 && check.findAll(ObjectCreationExpr.class).size() == 1;
    }
}
