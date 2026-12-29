package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** У класса @GroupSequence меняет Default, у интерфейса задаёт новую последовательность групп. */
public final class ValidationSequences {
    public static final String SEQUENCE = "GroupSequence";
    private static final Set<String> VALUE = Set.of("value");
    private static final int MAX_VISITED = 256;
    private final Set<TypeDeclaration<?>> reported = Collections.newSetFromMap(new IdentityHashMap<>());

    public String problem(TypeDeclaration<?> owner, AnnotationExpr sequence) {
        if (!standard(sequence)) {
            return "";
        }
        if (owner instanceof ClassOrInterfaceDeclaration type && type.isInterface()) {
            if (!reported.contains(type) && cyclic(type)) {
                return "Цикл в @GroupSequence у группы '" + type.getNameAsString()
                        + "'. Разорвите зависимость между последовательностями групп.";
            }
            return "";
        }
        List<Expression> entries = AnnotationValues.expressions(sequence, VALUE);
        boolean self = false;
        for (Expression item : entries) {
            if (!(item instanceof ClassExpr literal)) {
                return "";
            }
            String name = literal.getType().asString();
            if (ValidationGroups.identity(literal).equals(ValidationGroups.DEFAULT)) {
                return "У класса '" + owner.getNameAsString() + "' в @GroupSequence указан Default.class."
                        + " Укажите сам класс в позиции его группы по умолчанию.";
            }
            TypeDeclaration<?> declaration = resolve(literal);
            if (declaration == owner || declaration == null && (owner.getNameAsString().equals(name)
                    || owner.getFullyQualifiedName().filter(value -> value.equals(name) || value.endsWith("." + name))
                    .isPresent())) {
                self = true;
            }
        }
        if (!self && !entries.isEmpty()) {
            return "В последовательности @GroupSequence отсутствует " + owner.getNameAsString()
                    + ".class. Добавьте класс на этапе проверки его группы по умолчанию.";
        }
        return "";
    }

    /** Ищем путь обратно к начальной группе. Общий предок в двух ветвях сам по себе цикла не образует. */
    public boolean cyclic(TypeDeclaration<?> root) {
        Map<TypeDeclaration<?>, TypeDeclaration<?>> previous = new IdentityHashMap<>();
        Deque<TypeDeclaration<?>> queue = new ArrayDeque<>();
        queue.add(root);
        previous.put(root, root);
        while (!queue.isEmpty() && previous.size() <= MAX_VISITED) {
            TypeDeclaration<?> current = queue.removeFirst();
            AnnotationExpr sequence = of(current);
            if (sequence == null) {
                continue;
            }
            for (Expression item : AnnotationValues.expressions(sequence, VALUE)) {
                if (!(item instanceof ClassExpr literal)) {
                    continue;
                }
                TypeDeclaration<?> group = resolve(literal);
                if (group == root) {
                    reported.add(root);
                    for (TypeDeclaration<?> step = current; step != root; step = previous.get(step)) {
                        reported.add(step);
                    }
                    return true;
                }
                if (group instanceof ClassOrInterfaceDeclaration type && type.isInterface()
                        && previous.putIfAbsent(type, current) == null) {
                    queue.addLast(type);
                }
            }
        }
        return false;
    }

    public static AnnotationExpr of(TypeDeclaration<?> type) {
        return Annotations.find(type, SEQUENCE).filter(ValidationSequences::standard).orElse(null);
    }

    public static boolean standard(AnnotationExpr annotation) {
        return Constraints.isBeanValidation(annotation)
                && ProjectDeclarations.of(annotation).annotation(annotation).isEmpty();
    }

    public static TypeDeclaration<?> resolve(ClassExpr literal) {
        return ProjectDeclarations.of(literal).find(literal.getType().asString(), literal).orElse(null);
    }
}
