package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.body.AnnotationDeclaration;
import com.github.javaparser.ast.body.AnnotationMemberDeclaration;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.Constraints;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ValidationAccessors;
import ru.akvine.zond.rules.support.ValidationGroups;

import java.util.List;
import java.util.Set;

/** Ограничение относится к размеру самой коллекции. Аннотация элемента строки ограничивает только строку. */
public final class RequestSizeConstraints {
    private static final Set<String> MAX = Set.of("max");
    private static final Set<String> VALUE = Set.of("value");

    private RequestSizeConstraints() {
    }

    public static boolean bounded(TypeDeclaration<?> owner, NodeWithAnnotations<?> member, String name,
                                  Type type, ValidationGroups selected) {
        ValidationGroups groups = selected.localTo(owner);
        if (maximum(member.getAnnotations(), groups) || maximum(type.getAnnotations(), groups)) {
            return true;
        }
        for (MethodDeclaration method : ValidationAccessors.forProperty(owner, name)) {
            ValidationGroups active = method.getParentNode().orElse(null) instanceof TypeDeclaration<?> declaration
                    ? selected.localTo(declaration) : groups;
            if (maximum(method.getAnnotations(), active) || maximum(method.getType().getAnnotations(), active)) {
                return true;
            }
        }
        return false;
    }

    public static boolean maximum(List<AnnotationExpr> annotations, ValidationGroups groups) {
        for (AnnotationExpr annotation : annotations) {
            String name = annotation.getNameAsString();
            if (name.equals("Size.List") || name.endsWith(".constraints.Size.List")) {
                for (Expression item : AnnotationValues.expressions(annotation, VALUE)) {
                    if (item instanceof AnnotationExpr constraint && groups.active(constraint) && finiteSize(constraint)) {
                        return true;
                    }
                }
            } else if (groups.active(annotation) && (finiteSize(annotation) || composed(annotation))) {
                return true;
            }
        }
        return false;
    }

    public static boolean finiteSize(AnnotationExpr annotation) {
        if (!annotation.getName().getIdentifier().equals("Size") || !Constraints.isBeanValidation(annotation)
                || ProjectDeclarations.of(annotation).annotation(annotation).isPresent()) {
            return false;
        }
        return AnnotationValues.expressions(annotation, MAX).stream().anyMatch(RequestSizeConstraints::finite);
    }

    public static boolean composed(AnnotationExpr usage) {
        ProjectDeclarations declarations = ProjectDeclarations.of(usage);
        if (!declarations.declaresAnnotation(usage.getName().getIdentifier())) {
            return false;
        }
        AnnotationDeclaration declaration = declarations.annotation(usage).orElse(null);
        if (declaration == null || Annotations.find(declaration, "Constraint")
                .filter(Constraints::isBeanValidation).isEmpty()) {
            return false;
        }
        for (AnnotationExpr nested : declarations.metaAnnotations(usage)) {
            if (nested.getName().getIdentifier().equals("Size") && Constraints.isBeanValidation(nested)) {
                Expression override = override(declaration, usage);
                if (override != null ? finite(override) : finiteSize(nested)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static Expression override(AnnotationDeclaration declaration, AnnotationExpr usage) {
        for (BodyDeclaration<?> member : declaration.getMembers()) {
            if (!(member instanceof AnnotationMemberDeclaration attribute)) {
                continue;
            }
            AnnotationExpr override = Annotations.find(attribute, "OverridesAttribute").orElse(null);
            if (override == null || AnnotationValues.expressions(override, Set.of("constraint")).stream()
                    .noneMatch(value -> value.isClassExpr() && value.asClassExpr().getType().isClassOrInterfaceType()
                            && value.asClassExpr().getType().asClassOrInterfaceType().getNameAsString().equals("Size"))) {
                continue;
            }
            String name = attribute.getNameAsString();
            String target = AnnotationValues.expressions(override, Set.of("name")).stream()
                    .filter(Expression::isStringLiteralExpr).map(value -> value.asStringLiteralExpr().asString())
                    .findFirst().orElse(name);
            if (target.equals("max")) {
                List<Expression> values = AnnotationValues.expressions(usage, Set.of(name));
                return values.isEmpty() ? attribute.getDefaultValue().orElse(null) : values.getFirst();
            }
        }
        return null;
    }

    public static boolean finite(Expression value) {
        Expression current = Nodes.unwrap(value);
        for (int depth = 0; depth < 8; depth++) {
            Long number = ConstantOperations.number(current);
            if (number != null) {
                return number >= 0 && number < Integer.MAX_VALUE;
            }
            if (current.isNameExpr() && current.asNameExpr().getNameAsString().equals("MAX_VALUE")
                    || current.isFieldAccessExpr() && current.asFieldAccessExpr().getNameAsString().equals("MAX_VALUE")) {
                return false;
            }
            Expression initializer = ConstantOperations.stable(current);
            if (initializer == null) {
                // У явно указанной внешней константы при неполном classpath значение может быть недоступно.
                return true;
            }
            current = Nodes.unwrap(initializer);
        }
        return false;
    }
}
