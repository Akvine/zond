package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.WildcardType;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.ReturnContracts;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class RedundantConstructorTypeArgumentsRule extends AbstractRule {
    // Для этих реализаций параметры конструктора и целевой коллекции совпадают по порядку.
    private static final Map<String, Set<String>> TARGETS = Map.of(
            "ArrayList", Set.of("ArrayList", "List", "Collection"),
            "LinkedList", Set.of("LinkedList", "List", "Collection", "Queue", "Deque"),
            "ArrayDeque", Set.of("ArrayDeque", "Deque", "Queue", "Collection"),
            "HashMap", Set.of("HashMap", "Map"),
            "LinkedHashMap", Set.of("LinkedHashMap", "HashMap", "Map"),
            "TreeMap", Set.of("TreeMap", "SortedMap", "NavigableMap", "Map"),
            "HashSet", Set.of("HashSet", "Set", "Collection"),
            "LinkedHashSet", Set.of("LinkedHashSet", "HashSet", "Set", "Collection"),
            "TreeSet", Set.of("TreeSet", "SortedSet", "NavigableSet", "Set", "Collection"));

    @Override
    public String code() {
        return RuleCodes.REDUNDANT_CONSTRUCTOR_TYPE_ARGUMENTS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Находит повторение аргументов типа в инициализаторе коллекции и при делегировании конструктора";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ObjectCreationExpr creation : sourceFile.nodesOf(ObjectCreationExpr.class)) {
            if (creation.getType().getTypeArguments().filter(arguments -> !arguments.isEmpty()).isEmpty()
                    || creation.getTypeArguments().isPresent() || creation.getAnonymousClassBody().isPresent()
                    || creation.getScope().isPresent() || !creation.getArguments().isEmpty()) {
                continue;
            }
            if (creation.getParentNode().orElse(null) instanceof ExplicitConstructorInvocationStmt delegation
                    && repeatedParameter(delegation, creation)) {
                violations.add(violation(sourceFile, creation, "Аргументы типа коллекции повторяют тип параметра "
                        + "конструктора. Начиная с Java 8 можно использовать new "
                        + creation.getType().getNameAsString() + "<>()"));
            } else if (creation.getParentNode().orElse(null) instanceof VariableDeclarator variable
                    && variable.getType() instanceof ClassOrInterfaceType target && matches(target, creation.getType())) {
                violations.add(violation(sourceFile, creation, "Аргументы типа повторяют объявление '"
                        + variable.getNameAsString() + "'. Начиная с Java 7 здесь достаточно new "
                        + creation.getType().getNameAsString() + "<>()"));
            }
        }
        return violations;
    }

    public boolean repeatedParameter(ExplicitConstructorInvocationStmt invocation, ObjectCreationExpr creation) {
        if (!invocation.isThis() || invocation.getTypeArguments().isPresent()) {
            return false;
        }
        ClassOrInterfaceDeclaration owner = invocation.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null || !owner.getAnnotations().isEmpty()) {
            return false;
        }
        // После удаления явного типа может измениться выбор перегрузки. Требуем единственного кандидата.
        List<ConstructorDeclaration> candidates = owner.getConstructors().stream()
                .filter(constructor -> ReturnContracts.accepts(constructor, invocation.getArguments().size())).toList();
        if (candidates.size() != 1 || !candidates.getFirst().getTypeParameters().isEmpty()
                || candidates.getFirst().getParameters().stream().anyMatch(parameter -> parameter.isVarArgs())
                || invocation.findAncestor(ConstructorDeclaration.class)
                        .filter(caller -> caller == candidates.getFirst() || !caller.getTypeParameters().isEmpty()).isPresent()) {
            return false;
        }
        for (int i = 0; i < invocation.getArguments().size(); i++) {
            if (invocation.getArgument(i) == creation) {
                return candidates.getFirst().getParameter(i).getType() instanceof ClassOrInterfaceType target
                        && matches(target, creation.getType());
            }
        }
        return false;
    }

    public boolean matches(ClassOrInterfaceType target, ClassOrInterfaceType created) {
        String implementation = created.getNameAsString();
        String abstraction = target.getNameAsString();
        return TARGETS.getOrDefault(implementation, Set.of()).contains(abstraction)
                && target.getTypeArguments().equals(created.getTypeArguments())
                && target.findFirst(WildcardType.class).isEmpty()
                && created.findFirst(AnnotationExpr.class).isEmpty()
                && LibraryTypes.isType(created, "java.util." + implementation)
                && LibraryTypes.isType(target, "java.util." + abstraction);
    }
}
