package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ValuePlaceholders;
import ru.akvine.zond.rules.support.privacy.CredentialValues.Kind;

import java.util.Optional;
import java.util.Set;

/** Учитываем и имя свойства, и назначение принимающего поля или параметра. */
public final class CredentialInjection {
    private CredentialInjection() {
    }

    public static boolean microProfile(AnnotationExpr annotation) {
        return annotation.getName().getIdentifier().equals("ConfigProperty")
                && AnnotationOrigin.matches(annotation, "org.eclipse.microprofile.config.inject");
    }

    public static String target(AnnotationExpr annotation) {
        Node owner = annotation.getParentNode().orElse(null);
        if (owner instanceof FieldDeclaration field && field.getVariables().size() == 1) {
            return field.getVariable(0).getNameAsString();
        }
        if (owner instanceof Parameter parameter) {
            return parameter.getNameAsString();
        }
        if (owner instanceof MethodDeclaration method && method.getParameters().size() == 1) {
            return method.getNameAsString();
        }
        return "";
    }

    public static Optional<Expression> attribute(AnnotationExpr annotation, String name) {
        return AnnotationValues.expressions(annotation, Set.of(name)).stream().findFirst();
    }

    public static String key(AnnotationExpr annotation) {
        if (ValuePlaceholders.isValue(annotation)) {
            return attribute(annotation, "value").flatMap(JavaCredentialSites::text).orElse("");
        }
        if (microProfile(annotation)) {
            return attribute(annotation, "name").flatMap(JavaCredentialSites::text).orElse("");
        }
        return "";
    }

    public static boolean secretFallback(String text, boolean secret) {
        if (text.isEmpty() || text.length() > 16_384 || !text.startsWith("${")) {
            return false;
        }
        String placeholder = text;
        for (int i = 0; i < 12; i++) {
            int split = CredentialValues.separator(placeholder);
            if (split < 0) {
                return false;
            }
            String name = placeholder.substring(2, split).strip();
            if (secret || CredentialValues.secretKey(name)) {
                return CredentialValues.classify(secret ? "password" : name, placeholder) != Kind.ABSENT;
            }
            placeholder = placeholder.substring(split + 1, placeholder.length() - 1).strip();
        }
        return false;
    }

    public static boolean secretDefault(AnnotationExpr annotation) {
        return CredentialValues.secretKey(target(annotation)) || CredentialValues.secretKey(key(annotation));
    }
}
