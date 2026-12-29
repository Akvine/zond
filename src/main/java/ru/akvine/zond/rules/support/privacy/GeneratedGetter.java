package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.JacksonProperties;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LombokAccessors;

import java.util.Optional;
import java.util.Set;

/** Видимость сгенерированного метода для Jackson. Указание на поле имеет приоритет над уровнем класса. */
public enum GeneratedGetter {
    ABSENT, VISIBLE, IGNORED;

    public static GeneratedGetter of(TypeDeclaration<?> owner, FieldDeclaration field, String name) {
        String suffix = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        boolean bean = LombokAccessors.of(owner).readField("get" + suffix).filter(name::equals).isPresent();
        AnnotationExpr getter = annotation(field).or(() -> annotation(owner)).orElse(null);
        if (getter == null) {
            return bean ? VISIBLE : ABSENT;
        }
        String access = AnnotationValues.expressions(getter, Set.of("value")).stream()
                .map(LibrarySymbols::constantName).findFirst().orElse("PUBLIC");
        if (access.equals("NONE")) {
            return ABSENT;
        }
        boolean explicit = false;
        for (Expression argument : AnnotationValues.expressions(getter, Set.of("onMethod_", "onMethod"))) {
            if (!(argument instanceof AnnotationExpr directive)
                    || !AnnotationOrigin.matches(directive, "com.fasterxml.jackson.annotation")) {
                continue;
            }
            String annotation = directive.getName().getIdentifier();
            if (annotation.equals("JsonIgnore") && JacksonProperties.option(directive, "value", true)) {
                return IGNORED;
            }
            if (annotation.equals("JsonProperty")) {
                if (AnnotationValues.expressions(directive, Set.of("access")).stream()
                        .map(LibrarySymbols::constantName).anyMatch("WRITE_ONLY"::equals)) {
                    return IGNORED;
                }
                explicit = true;
            }
            explicit |= annotation.equals("JsonGetter");
        }
        return explicit || bean && access.equals("PUBLIC") ? VISIBLE : ABSENT;
    }

    public static Optional<AnnotationExpr> annotation(NodeWithAnnotations<?> target) {
        return Annotations.find(target, "Getter")
                .filter(annotation -> AnnotationOrigin.matches(annotation, "lombok"));
    }
}
