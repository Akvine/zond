package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LibrarySymbols;

/** Имена режимов проверяем вместе с типом enum. Аргумент-строка "PESSIMISTIC_WRITE" может быть ключом. */
public final class JpaLocks {
    private static final Set<String> ACTIVE = Set.of("READ", "WRITE", "OPTIMISTIC", "OPTIMISTIC_FORCE_INCREMENT",
            "PESSIMISTIC_READ", "PESSIMISTIC_WRITE", "PESSIMISTIC_FORCE_INCREMENT");

    private JpaLocks() {
    }

    public static Optional<String> mode(Expression value) {
        String mode = LibrarySymbols.constantName(value);
        if (!ACTIVE.contains(mode) && !mode.equals("NONE")) {
            return Optional.empty();
        }
        if (LibrarySymbols.constantOwner(value, "jakarta.persistence.LockModeType")
                || LibrarySymbols.constantOwner(value, "javax.persistence.LockModeType")
                || LibrarySymbols.constantOwner(value, "org.hibernate.LockMode")) {
            return Optional.of(mode);
        }
        return Optional.empty();
    }

    public static Optional<String> mode(MethodDeclaration method) {
        AnnotationExpr lock = Annotations.find(method, "Lock")
                .filter(annotation -> AnnotationOrigin.matches(annotation, "org.springframework.data.jpa.repository"))
                .orElse(null);
        if (lock == null) {
            return Optional.empty();
        }
        List<Expression> values = AnnotationValues.expressions(lock, Set.of("value"));
        return values.size() == 1 ? mode(values.getFirst()) : Optional.empty();
    }

    public static Optional<String> mode(MethodCallExpr call) {
        int position = switch (call.getNameAsString()) {
            case "find" -> 2;
            case "lock", "refresh" -> 1;
            case "setLockMode" -> 0;
            default -> -1;
        };
        return position >= 0 && position < call.getArguments().size()
                ? mode(call.getArgument(position)) : Optional.empty();
    }

    public static boolean active(String mode) {
        return ACTIVE.contains(mode);
    }
}
