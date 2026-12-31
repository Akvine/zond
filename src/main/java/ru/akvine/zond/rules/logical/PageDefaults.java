package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Queries;

public final class PageDefaults {
    private PageDefaults() {
    }

    public static boolean sorted(Parameter parameter) {
        return parameter.findAll(AnnotationExpr.class).stream().anyMatch(PageDefaults::sorted);
    }

    public static boolean sorted(AnnotationExpr annotation) {
        String name = annotation.getName().getIdentifier();
        if (!(name.equals("PageableDefault") || name.equals("SortDefault"))
                || !AnnotationOrigin.matches(annotation, "org.springframework.data.web")) {
            return false;
        }
        if (Queries.member(annotation, "sort").filter(PageDefaults::nonEmpty).isPresent()) {
            return true;
        }
        if (!name.equals("SortDefault")) {
            return false;
        }
        return annotation.isSingleMemberAnnotationExpr()
                ? nonEmpty(annotation.asSingleMemberAnnotationExpr().getMemberValue())
                : Queries.member(annotation, "value").filter(PageDefaults::nonEmpty).isPresent();
    }

    public static boolean nonEmpty(Expression input) {
        if (input.isArrayInitializerExpr()) {
            return input.asArrayInitializerExpr().getValues().stream().anyMatch(PageDefaults::nonEmpty);
        }
        return ConstantValues.evaluate(input).map(value -> value instanceof String name && !name.isBlank()).orElse(true);
    }
}
