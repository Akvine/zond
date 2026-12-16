package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.FieldStyle;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class ConcreteCollectionFieldRule extends AbstractRule {
    private static final Map<String, String> INTERFACES = Map.of(
            "ArrayList", "List", "HashSet", "Set", "LinkedHashSet", "Set", "TreeSet", "NavigableSet",
            "HashMap", "Map", "LinkedHashMap", "Map", "TreeMap", "NavigableMap", "ConcurrentHashMap", "ConcurrentMap");
    private static final Set<String> INTERFACE_OPERATIONS = Set.of(
            "get", "put", "putAll", "putIfAbsent", "contains", "containsKey", "containsValue", "isEmpty",
            "size", "clear", "values", "entrySet", "keySet", "iterator", "remove", "removeAll", "add",
            "addAll", "stream", "forEach", "retainAll", "set", "toArray", "indexOf", "subList", "merge",
            "compute", "computeIfAbsent", "computeIfPresent", "getOrDefault", "equals", "hashCode", "toString");

    @Override
    public String code() {
        return RuleCodes.CONCRETE_COLLECTION_FIELD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет поля API с конкретным типом коллекции, для которых в классе достаточно интерфейса";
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
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<VariableDeclarator> candidates = new ArrayList<>();
        for (FieldDeclaration field : sourceFile.nodesOf(FieldDeclaration.class)) {
            if (!(field.isPublic() || field.isProtected()) || !FieldStyle.eligible(field)
                    || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                    || !FieldStyle.eligible(owner)) {
                continue;
            }
            VariableDeclarator variable = field.getVariable(0);
            String type = LocalTypes.typeName(variable.getType());
            if (!INTERFACES.containsKey(type)) {
                continue;
            }
            String namespace = type.equals("ConcurrentHashMap") ? "java.util.concurrent." : "java.util.";
            if (LibraryTypes.isType(variable.getType(), namespace + type)) {
                candidates.add(variable);
            }
        }
        List<Violation> violations = new ArrayList<>();
        Map<String, List<Expression>> references = FieldStyle.references(sourceFile, candidates);
        for (VariableDeclarator variable : candidates) {
            String type = LocalTypes.typeName(variable.getType());
            if (onlyInterfaceMethods(variable, type, references.get(variable.getNameAsString()))) {
                violations.add(violation(sourceFile, variable, "Поле '" + variable.getNameAsString()
                        + "' раскрывает реализацию " + type + ". В классе достаточно интерфейса " + INTERFACES.get(type)
                        + ". Перед изменением проверьте клиентов и совместимость API"));
            }
        }
        return violations;
    }

    public boolean onlyInterfaceMethods(VariableDeclarator variable, String type, List<Expression> references) {
        boolean used = false;
        for (Expression use : references) {
            if (use instanceof FieldAccessExpr access && !access.getScope().isThisExpr()) {
                return false;
            }
            if (LocalTypes.findDeclaration(use).orElse(null) != variable) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof AssignExpr assignment && assignment.getTarget() == use) {
                continue;
            }
            if (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != use
                    || !INTERFACE_OPERATIONS.contains(call.getNameAsString())
                    || type.equals("ConcurrentHashMap") && needsConcurrentHashMap(call)) {
                return false;
            }
            used = true;
        }
        return used;
    }

    public boolean needsConcurrentHashMap(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "contains" -> true;
            case "forEach" -> call.getArguments().size() != 1;
            // keySet() возвращает конкретный KeySetView, который может требоваться клиенту.
            case "keySet" -> !call.getArguments().isEmpty()
                    || !(call.getParentNode().orElse(null) instanceof MethodCallExpr next)
                    || next.getScope().orElse(null) != call || !next.getNameAsString().equals("iterator");
            default -> false;
        };
    }
}
