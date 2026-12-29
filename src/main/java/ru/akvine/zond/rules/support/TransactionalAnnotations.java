package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.loaders.ProjectDeclarations;

@UtilityClass
public class TransactionalAnnotations {
    private static final String TRANSACTIONAL = "Transactional";
    private static final Set<String> NAMES = Set.of(TRANSACTIONAL);
    private static final String READ_ONLY = "readOnly";

    // Режимы, при которых метод обязан получить собственное поведение, а не просто присоединиться к транзакции
    private static final Set<String> OWN_BEHAVIOR_PROPAGATIONS =
            Set.of("REQUIRES_NEW", "NESTED", "NOT_SUPPORTED", "NEVER");
    private static final Set<String> WITHOUT_TRANSACTION = Set.of("NOT_SUPPORTED", "NEVER");
    private static final Set<String> PROPAGATION_ATTRIBUTES = Set.of("propagation", "value");

    // rollbackFor / rollbackForClassName - spring, rollbackOn - jakarta / javax
    private static final Set<String> ROLLBACK_ATTRIBUTES = Set.of("rollbackFor", "rollbackForClassName", "rollbackOn");

    /**
     * Сравниваем по простому имени, чтобы поймать и @Transactional, и полное имя (spring / jakarta / javax).
     * Составная аннотация проекта ({@code @TransactionalService}, объявленная с {@code @Transactional}) дает ту
     * же транзакцию: возвращается {@code @Transactional} из ее объявления - по ней читаются параметры
     */
    public Optional<AnnotationExpr> find(NodeWithAnnotations<?> node) {
        return Annotations.findEffective(node, NAMES);
    }

    public boolean isPresent(NodeWithAnnotations<?> node) {
        return find(node).isPresent();
    }

    /**
     * Аннотация на методе полностью заменяет аннотацию на классе; аннотация на классе действует на public-методы.
     * Spring ищет ее так же, как здесь: на самом методе, на методе интерфейса или предка, который он
     * переопределяет, на классе, а затем на предках и интерфейсах класса ({@code @Transactional} наследуется)
     *
     * @return аннотация, которая определяет транзакцию метода
     */
    public Optional<AnnotationExpr> findEffective(MethodDeclaration method) {
        Optional<AnnotationExpr> onMethod = find(method);
        if (onMethod.isPresent()) {
            return onMethod;
        }
        Optional<TypeDeclaration<?>> owner = method.getParentNode()
                .filter(parent -> parent instanceof TypeDeclaration<?>)
                .map(parent -> (TypeDeclaration<?>) parent);
        if (owner.isEmpty()) {
            return Optional.empty();
        }
        List<TypeDeclaration<?>> ancestors = ProjectDeclarations.of(method).ancestors(owner.get());
        if (!method.isPrivate() && !method.isStatic()) {
            Optional<AnnotationExpr> onOverridden = ancestors.stream()
                    .flatMap(ancestor -> ancestor.getMethodsByName(method.getNameAsString()).stream())
                    .filter(declared -> MethodSignatures.overrides(method, declared))
                    .map(TransactionalAnnotations::find)
                    .flatMap(Optional::stream)
                    .findFirst();
            if (onOverridden.isPresent()) {
                return onOverridden;
            }
        }
        if (!method.isPublic() && !isInterface(owner.get())) {
            return Optional.empty();
        }
        Optional<AnnotationExpr> onType = find(owner.get());
        if (onType.isPresent()) {
            return onType;
        }
        return ancestors.stream()
                .map(TransactionalAnnotations::find)
                .flatMap(Optional::stream)
                .findFirst();
    }

    public boolean isReadOnly(AnnotationExpr annotation) {
        return annotation.isNormalAnnotationExpr()
                && annotation.asNormalAnnotationExpr().getPairs().stream()
                        .anyMatch(pair -> READ_ONLY.equals(pair.getNameAsString())
                                && pair.getValue().isBooleanLiteralExpr()
                                && pair.getValue().asBooleanLiteralExpr().getValue());
    }

    /** Аннотация, при которой вызов через прокси выполняется в транзакции. */
    public Optional<AnnotationExpr> transactionOf(MethodDeclaration method) {
        return method.isPrivate() || method.isStatic()
                ? Optional.empty()
                : findEffective(method).filter(annotation -> !excludesTransaction(annotation));
    }

    public boolean supportsOnly(AnnotationExpr annotation) {
        return memberValues(annotation).stream()
                .map(TransactionalAnnotations::lastIdentifier)
                .anyMatch("SUPPORTS"::equals);
    }

    public boolean mandatory(AnnotationExpr annotation) {
        return memberValues(annotation).stream().map(TransactionalAnnotations::lastIdentifier)
                .anyMatch("MANDATORY"::equals);
    }

    public boolean excludesTransaction(AnnotationExpr annotation) {
        return findOwnBehaviorPropagation(annotation)
                .filter(WITHOUT_TRANSACTION::contains)
                .isPresent();
    }

    private boolean isInterface(TypeDeclaration<?> type) {
        return type instanceof ClassOrInterfaceDeclaration declaration && declaration.isInterface();
    }

    /**
     * @return режим вроде REQUIRES_NEW, если он задан в аннотации (propagation у spring, value у jakarta / javax)
     */
    public Optional<String> findOwnBehaviorPropagation(AnnotationExpr annotation) {
        return memberValues(annotation).stream()
                .map(TransactionalAnnotations::lastIdentifier)
                .filter(OWN_BEHAVIOR_PROPAGATIONS::contains)
                .findFirst();
    }

    /**
     * @return true, если в аннотации явно задано, при каких исключениях откатывать транзакцию
     */
    public boolean hasRollbackRule(AnnotationExpr annotation) {
        return annotation.isNormalAnnotationExpr()
                && annotation.asNormalAnnotationExpr().getPairs().stream()
                        .anyMatch(pair -> ROLLBACK_ATTRIBUTES.contains(pair.getNameAsString()));
    }

    /** Проверяем область действия rollbackFor отдельно для каждого объявленного исключения. */
    public boolean coversChecked(AnnotationExpr annotation, MethodDeclaration method, String name) {
        return coversChecked(annotation, ExceptionNames.hierarchy(method, name));
    }

    public boolean coversChecked(AnnotationExpr annotation, List<String> names) {
        return coversChecked(annotation, names, false);
    }

    public boolean coversChecked(AnnotationExpr annotation, List<String> names, boolean allExceptions) {
        return switch (rollbackDecision(annotation, names)) {
            case INCLUDE, UNRESOLVED -> true;
            case EXCLUDE -> false;
            case DEFAULT -> allExceptions && (names.contains("java.lang.Exception")
                    || !names.contains("java.lang.Throwable"));
        };
    }

    public enum RollbackDecision {
        INCLUDE, EXCLUDE, DEFAULT, UNRESOLVED
    }

    public RollbackDecision rollbackDecision(AnnotationExpr annotation, List<String> names) {
        if (!annotation.isNormalAnnotationExpr()) {
            return RollbackDecision.DEFAULT;
        }
        List<String> hierarchy = new ArrayList<>(names);
        if (!hierarchy.contains("java.lang.Throwable")) {
            if (!hierarchy.contains("java.lang.Exception")) {
                hierarchy.add("java.lang.Exception");
            }
            hierarchy.add("java.lang.Throwable");
        }
        List<Expression> include = AnnotationValues.expressions(annotation, ROLLBACK_ATTRIBUTES);
        List<Expression> exclude = AnnotationValues.expressions(
                annotation, Set.of("noRollbackFor", "noRollbackForClassName", "dontRollbackOn"));
        for (String parent : hierarchy) {
            // Spring добавляет положительные правила первыми. При одинаковой глубине побеждает первое.
            if (matches(parent, include)) {
                return RollbackDecision.INCLUDE;
            }
            if (matches(parent, exclude)) {
                return RollbackDecision.EXCLUDE;
            }
        }
        if (include.stream().anyMatch(rule -> !rule.isClassExpr() && pattern(rule).isEmpty())) {
            return RollbackDecision.UNRESOLVED;
        }
        return RollbackDecision.DEFAULT;
    }

    public Optional<String> pattern(Expression expression) {
        return ConstantValues.evaluate(expression).filter(String.class::isInstance).map(String.class::cast);
    }

    public boolean matches(String type, List<Expression> rules) {
        for (Expression rule : rules) {
            String actual = type.contains(".") ? type : ExceptionNames.qualified(rule, type);
            if (rule.isClassExpr() && rule.asClassExpr().getType().isClassOrInterfaceType()) {
                String written = rule.asClassExpr().getType().asClassOrInterfaceType().getNameWithScope();
                String expected = ExceptionNames.qualified(rule, written);
                if (expected.equals(actual)) {
                    return true;
                }
            } else if (pattern(rule).filter(actual::contains).isPresent()) {
                return true;
            }
        }
        return false;
    }

    private List<Expression> memberValues(AnnotationExpr annotation) {
        if (annotation.isSingleMemberAnnotationExpr()) {
            return List.of(annotation.asSingleMemberAnnotationExpr().getMemberValue());
        }
        if (annotation.isNormalAnnotationExpr()) {
            return annotation.asNormalAnnotationExpr().getPairs().stream()
                    .filter(pair -> PROPAGATION_ATTRIBUTES.contains(pair.getNameAsString()))
                    .map(pair -> pair.getValue())
                    .toList();
        }
        return List.of();
    }

    // Propagation.REQUIRES_NEW -> REQUIRES_NEW
    private String lastIdentifier(Expression expression) {
        if (expression.isFieldAccessExpr()) {
            return expression.asFieldAccessExpr().getNameAsString();
        }
        if (expression.isNameExpr()) {
            return expression.asNameExpr().getNameAsString();
        }
        return "";
    }
}
