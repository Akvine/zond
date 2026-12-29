package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Ограничение учитывается только в активной группе и на пути успешной валидации. */
public final class LogConstraints {
    private static final Set<String> FLAGS = Set.of("CASE_INSENSITIVE", "MULTILINE", "UNICODE_CASE");
    private static final Set<String> VALIDATED = Set.of("Validated");
    private static final Set<String> VALUE = Set.of("value");

    private LogConstraints() {
    }

    public static boolean direct(MethodDeclaration method, Parameter input, Parameter declared) {
        if (!patterns(input) && (declared == input || !patterns(declared)) || errors(input) != null) {
            return false;
        }
        Optional<AnnotationExpr> validated = validation(method);
        if (validated.isEmpty() && method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner) {
            validated = validation(owner);
        }
        if (validated.isEmpty()) {
            return false;
        }
        List<Expression> groups = AnnotationValues.expressions(validated.get(), VALUE);
        ValidationGroups active = groups.isEmpty() ? ValidationGroups.defaults() : ValidationGroups.from(groups);
        int excluded = excluded(input, active);
        if (declared != input) {
            excluded |= excluded(declared, active);
        }
        return excluded == LineBreakPattern.BOTH;
    }

    public static boolean patterns(Parameter parameter) {
        return parameter.getAnnotations().stream().anyMatch(annotation ->
                annotation.getName().getIdentifier().equals("Pattern") || annotation.getNameAsString().endsWith("Pattern.List"));
    }

    public static Optional<AnnotationExpr> validation(NodeWithAnnotations<?> node) {
        return Annotations.findEffective(node, VALIDATED)
                .filter(annotation -> AnnotationOrigin.matches(annotation, "org.springframework.validation.annotation"));
    }

    public static Parameter errors(Parameter parameter) {
        if (!(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)) {
            return null;
        }
        int next = method.getParameters().indexOf(parameter) + 1;
        if (next <= 0 || next >= method.getParameters().size()) {
            return null;
        }
        Parameter candidate = method.getParameter(next);
        String type = LocalTypes.typeName(candidate.getType());
        return type.equals("BindingResult") || type.equals("Errors") ? candidate : null;
    }

    public static boolean accepted(Parameter parameter, Expression observation) {
        Parameter errors = errors(parameter);
        if (errors == null) {
            return true;
        }
        return Guards.guardedByBranch(observation, (test, truth) -> !truth && test instanceof MethodCallExpr call
                && call.getNameAsString().equals("hasErrors") && call.getArguments().isEmpty()
                && call.getScope().map(LocalTypes::aliasReference).flatMap(LocalTypes::findDeclaration).orElse(null) == errors
                && !ConstantValues.isReassigned(errors));
    }

    public static int excluded(NodeWithAnnotations<?> element, ValidationGroups groups) {
        int result = 0;
        for (AnnotationExpr annotation : element.getAnnotations()) {
            if (annotation.getName().getIdentifier().equals("List") && annotation.getNameAsString().endsWith("Pattern.List")) {
                for (Expression item : AnnotationValues.expressions(annotation, VALUE)) {
                    if (item instanceof AnnotationExpr nested) {
                        result |= excluded(nested, groups);
                    }
                }
            } else {
                result |= excluded(annotation, groups);
            }
        }
        return result;
    }

    public static int excluded(AnnotationExpr pattern, ValidationGroups groups) {
        if (!pattern.getName().getIdentifier().equals("Pattern") || !Constraints.isBeanValidation(pattern)
                || ProjectDeclarations.of(pattern).annotation(pattern).isPresent() || !groups.active(pattern)) {
            return 0;
        }
        for (Expression flag : AnnotationValues.expressions(pattern, Set.of("flags"))) {
            if (!FLAGS.contains(LibrarySymbols.constantName(flag))) {
                // DOTALL и UNIX_LINES меняют алфавит точки, COMMENTS меняет само выражение.
                return 0;
            }
        }
        List<Expression> expressions = AnnotationValues.expressions(pattern, Set.of("regexp"));
        return expressions.size() == 1 ? FullMatchChecks.string(expressions.getFirst())
                .map(LineBreakPattern::excludedByFullMatch).orElse(0) : 0;
    }
}
