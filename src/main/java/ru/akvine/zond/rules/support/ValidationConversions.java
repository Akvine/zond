package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class ValidationConversions {
    private static final Set<String> FROM = Set.of("from");
    private static final Set<String> TO = Set.of("to");
    private static final Set<String> VALUE = Set.of("value");

    private ValidationConversions() {
    }

    public record Conversion(ClassExpr source, ClassExpr destination) {
        public String origin() {
            return source == null ? ValidationGroups.DEFAULT : ValidationGroups.identity(source);
        }
    }

    public static boolean container(AnnotationExpr annotation) {
        String name = annotation.getNameAsString();
        return name.equals("ConvertGroup.List") || name.endsWith(".groups.ConvertGroup.List");
    }

    public static List<Conversion> of(NodeWithAnnotations<?> member) {
        if (member.getAnnotations().isEmpty()) {
            return List.of();
        }
        List<Conversion> result = new ArrayList<>();
        for (AnnotationExpr annotation : member.getAnnotations()) {
            if (container(annotation)) {
                for (Expression item : AnnotationValues.expressions(annotation, VALUE)) {
                    if (item instanceof AnnotationExpr nested) {
                        add(result, nested);
                    }
                }
            } else {
                add(result, annotation);
            }
        }
        return result;
    }

    public static void add(List<Conversion> result, AnnotationExpr annotation) {
        if (!annotation.getName().getIdentifier().equals("ConvertGroup") || !Constraints.isBeanValidation(annotation)
                || ProjectDeclarations.of(annotation).annotation(annotation).isPresent()) {
            return;
        }
        ClassExpr source = literal(annotation, FROM);
        ClassExpr destination = literal(annotation, TO);
        if (destination != null) {
            result.add(new Conversion(source, destination));
        }
    }

    public static ClassExpr literal(AnnotationExpr annotation, Set<String> attributes) {
        for (Expression item : AnnotationValues.expressions(annotation, attributes)) {
            if (item instanceof ClassExpr literal) {
                return literal;
            }
        }
        return null;
    }
}
