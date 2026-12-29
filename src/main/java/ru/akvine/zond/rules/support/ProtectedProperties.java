package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.privacy.DiagnosticMethods;
import ru.akvine.zond.rules.support.privacy.PropertyAssignments;
import ru.akvine.zond.rules.support.privacy.ProtectionProof;

import java.util.List;
import java.util.Map;

/** Защиту доказываем по всем наблюдаемым записям конкретного поля в пределах модуля. */
public final class ProtectedProperties {
    private static final PerSources<ProtectedProperties> CACHE = new PerSources<>();
    private final Map<TypeDeclaration<?>, Map<String, Assigned>> values;

    public enum Assigned {
        PROTECTED, PLAIN, UNKNOWN
    }

    public static ProtectedProperties of(List<SourceFile> sources) {
        return CACHE.get(sources, ProtectedProperties::new);
    }

    private ProtectedProperties(List<SourceFile> sources) {
        values = new PropertyAssignments().collect(sources);
    }

    public boolean isProtected(TypeDeclaration<?> owner, String property) {
        Map<String, Assigned> fields = values.get(owner);
        return fields != null && fields.get(property) == Assigned.PROTECTED;
    }

    public boolean isProtectedValue(Expression expression) {
        Expression value = assignedValue(expression);
        if (SecretExposure.isProtectingCall(value)) {
            return new ProtectionProof().classify(value) == Assigned.PROTECTED;
        }
        if (value instanceof MethodCallExpr call && call.getArguments().isEmpty()) {
            String name = PropertyAccess.readProperty(call).orElse(call.getNameAsString());
            TypeDeclaration<?> owner = call.getScope().isPresent()
                    ? DiagnosticMethods.owner(call.getScope().get()).orElse(null)
                    : DiagnosticMethods.enclosing(call).orElse(null);
            return isProtected(owner, name);
        }
        if (value.isFieldAccessExpr()) {
            return isProtected(DiagnosticMethods.owner(value.asFieldAccessExpr().getScope()).orElse(null),
                    value.asFieldAccessExpr().getNameAsString());
        }
        if (value.isNameExpr() && LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration) {
            return isProtected(DiagnosticMethods.enclosing(variable).orElse(null), variable.getNameAsString());
        }
        return false;
    }

    /** Цикл в полях или ошибочном исходнике не должен прерывать анализ всего проекта. */
    public static Expression assignedValue(Expression argument) {
        Expression current = Nodes.unwrap(argument);
        for (int step = 0; current.isNameExpr() && step < 16; step++) {
            Expression next = LocalTypes.findDeclaration(current)
                    .filter(VariableDeclarator.class::isInstance)
                    .map(VariableDeclarator.class::cast)
                    .filter(variable -> !ConstantValues.isReassigned(variable))
                    .flatMap(VariableDeclarator::getInitializer).orElse(null);
            if (next == null || next == current) {
                break;
            }
            current = Nodes.unwrap(next);
        }
        return current;
    }
}
