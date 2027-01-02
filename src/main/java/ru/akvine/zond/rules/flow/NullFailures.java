package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;

import java.util.HashSet;
import java.util.Set;

/** Независимые от остальных аргументов условия вида «_, null -> fail» в исходниках и JAR. */
public final class NullFailures {
    private static final Set<String> CONTRACTS = Set.of("org.jetbrains.annotations.Contract", "org.springframework.lang.Contract");

    private NullFailures() {
    }

    public static Set<Integer> from(CallableDeclaration<?> method) {
        for (AnnotationExpr annotation : method.getAnnotations()) {
            if (annotation.getName().getIdentifier().equals("Contract") && supported(annotation)) {
                return AnnotationValues.expressions(annotation, Set.of("value")).stream()
                        .findFirst().flatMap(ConstantValues::evaluate).filter(String.class::isInstance)
                        .map(String.class::cast).map(text -> parse(text, method.getParameters().size())).orElse(Set.of());
            }
        }
        return Set.of();
    }

    private static boolean supported(AnnotationExpr annotation) {
        if (annotation.getName().getQualifier().isPresent()) {
            return CONTRACTS.contains(annotation.getNameAsString());
        }
        return CONTRACTS.stream().anyMatch(owner -> LibraryTypes.imported(annotation, owner, "Contract"))
                || ProjectDeclarations.of(annotation).annotation(annotation)
                .flatMap(TypeDeclaration::getFullyQualifiedName).filter(CONTRACTS::contains).isPresent();
    }

    public static Set<Integer> parse(String contract, int arity) {
        Set<Integer> checked = new HashSet<>();
        for (String clause : contract.split(";")) {
            String[] sides = clause.split("->", 2);
            if (sides.length != 2 || !sides[1].strip().equals("fail")) {
                continue;
            }
            String[] inputs = sides[0].split(",", -1);
            if (inputs.length != arity) {
                continue;
            }
            int position = -1;
            for (int i = 0; i < inputs.length; i++) {
                String input = inputs[i].strip();
                if (position < 0 && input.equals("null")) {
                    position = i;
                } else if (!input.equals("_")) {
                    position = -1;
                    break;
                }
            }
            if (position >= 0) {
                checked.add(position);
            }
        }
        return Set.copyOf(checked);
    }
}
