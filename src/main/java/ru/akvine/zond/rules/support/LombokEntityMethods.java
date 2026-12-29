package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;

import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** Набор полей определяется по отдельности для каждого метода Lombok. */
public final class LombokEntityMethods {
    public static final String EQUALITY = "EqualsAndHashCode";
    public static final String STRING = "ToString";

    private LombokEntityMethods() {
    }

    public static boolean generated(ClassOrInterfaceDeclaration entity, String annotation) {
        return entity.getMethods().stream().noneMatch(method -> implementsMethod(method, annotation));
    }

    public static boolean implementsMethod(MethodDeclaration method, String annotation) {
        if (method.isStatic()) {
            return false;
        }
        if (annotation.equals(STRING)) {
            return method.getNameAsString().equals("toString") && method.getParameters().isEmpty();
        }
        return method.getNameAsString().equals("hashCode") && method.getParameters().isEmpty()
                || MethodCalls.overridesObjectEquals(method);
    }

    public static Set<String> includedRelations(ClassOrInterfaceDeclaration entity, String generator) {
        Set<String> included = includedFields(entity, generator);
        included.retainAll(JpaEntities.relationNames(entity));
        return included;
    }

    public static Set<String> directFields(ClassOrInterfaceDeclaration entity, String generator) {
        Set<String> included = new TreeSet<>();
        if (!generated(entity, generator)) {
            return included;
        }
        Optional<AnnotationExpr> annotation = Annotations.find(entity, generator)
                .filter(value -> AnnotationOrigin.matches(value, "lombok"));
        Optional<Expression> only = argument(annotation, "of");
        Optional<Expression> exclude = argument(annotation, "exclude");
        boolean explicit = argument(annotation, "onlyExplicitlyIncluded")
                .flatMap(ConstantValues::condition).orElse(false);
        for (FieldDeclaration field : entity.getFields()) {
            if (field.isStatic() || marked(field, generator, "Exclude")) {
                continue;
            }
            boolean selected = marked(field, generator, "Include");
            for (VariableDeclarator variable : field.getVariables()) {
                String name = variable.getNameAsString();
                if (selected || !explicit && !name.startsWith("$")
                        && !(field.isTransient() && generator.equals(EQUALITY))
                        && only.map(value -> lists(value, name)).orElse(true)
                        && exclude.filter(value -> lists(value, name)).isEmpty()) {
                    included.add(name);
                }
            }
        }
        String option = EQUALITY.equals(generator) ? "replaces" : "name";
        for (MethodDeclaration method : entity.getMethods()) {
            if (method.isStatic() || !method.getParameters().isEmpty() || !marked(method, generator, "Include")) {
                continue;
            }
            String target = Annotations.find(method, "Include")
                    .flatMap(annotationValue -> argument(Optional.of(annotationValue), option))
                    .flatMap(FullMatchChecks::string).filter(name -> !name.isEmpty())
                    .orElse(method.getNameAsString());
            // Явно включённое поле и метод могут отображаться одновременно.
            if (entity.getFieldByName(target).filter(field -> marked(field, generator, "Include")).isEmpty()) {
                included.remove(target);
            }
        }
        return included;
    }

    public static Set<String> includedFields(ClassOrInterfaceDeclaration entity, String generator) {
        Set<String> included = directFields(entity, generator);
        if (!generated(entity, generator)) {
            return included;
        }
        for (MethodDeclaration method : entity.getMethods()) {
            if (!method.isStatic() && marked(method, generator, "Include")) {
                JpaEntities.getterName(method).ifPresent(included::add);
            }
        }
        return included;
    }

    public static boolean marked(NodeWithAnnotations<?> member, String generator, String marker) {
        String suffix = generator + "." + marker;
        for (AnnotationExpr annotation : member.getAnnotations()) {
            String name = annotation.getNameAsString();
            if (name.equals(suffix) && notShadowed(annotation, generator) || name.equals("lombok." + suffix)
                    || name.equals(marker) && LibraryTypes.imported(annotation, "lombok." + suffix, marker)) {
                return true;
            }
        }
        return false;
    }

    private static boolean notShadowed(AnnotationExpr annotation, String generator) {
        return annotation.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .noneMatch(item -> !item.isAsterisk() && item.getName().getIdentifier().equals(generator)
                        && !item.getNameAsString().equals("lombok." + generator));
    }

    private static Optional<Expression> argument(Optional<AnnotationExpr> annotation, String name) {
        return annotation.flatMap(AnnotationExpr::toNormalAnnotationExpr)
                .flatMap(normal -> normal.getPairs().stream().filter(pair -> pair.getNameAsString().equals(name))
                        .map(MemberValuePair::getValue).findFirst());
    }

    private static boolean lists(Expression value, String name) {
        if (value.isArrayInitializerExpr()) {
            return value.asArrayInitializerExpr().getValues().stream().anyMatch(element -> lists(element, name));
        }
        return FullMatchChecks.string(value).filter(name::equals).isPresent();
    }
}
