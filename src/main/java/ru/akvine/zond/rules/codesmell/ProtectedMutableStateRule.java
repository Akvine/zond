package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;

import java.util.ArrayList;
import java.util.List;

@Component
public class ProtectedMutableStateRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.PROTECTED_MUTABLE_STATE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Находит защищённые поля коллекций, с которыми работает только объявивший их класс";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    public static final Set<String> COLLECTIONS = Set.of("Map", "List", "Set", "HashMap", "HashSet",
            "ArrayList", "LinkedHashMap", "LinkedHashSet", "Deque", "Queue", "Collection", "TreeMap", "TreeSet");
    public static final Set<String> WRITES = Set.of("add", "put", "addAll", "putAll", "clear", "set",
            "offer", "remove", "removeAll", "replace", "computeIfAbsent");

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        Map<String, Candidate> candidates = new HashMap<>();
        for (SourceFile source : sourceFiles) {
            for (FieldDeclaration field : source.nodesOf(FieldDeclaration.class)) {
                if (candidate(field)) {
                    VariableDeclarator variable = field.getVariable(0);
                    Candidate state = new Candidate(source, variable, field.getParentNode().orElseThrow());
                    Candidate other = candidates.putIfAbsent(variable.getNameAsString(), state);
                    if (other != null) {
                        other.external = true;
                    }
                }
            }
        }
        if (candidates.isEmpty()) {
            return List.of();
        }
        for (SourceFile source : sourceFiles) {
            for (FieldAccessExpr access : source.nodesOf(FieldAccessExpr.class)) {
                recordAccess(candidates.get(access.getNameAsString()), access);
            }
            for (NameExpr name : source.nodesOf(NameExpr.class)) {
                recordAccess(candidates.get(name.getNameAsString()), name);
            }
            for (StringLiteralExpr literal : source.nodesOf(StringLiteralExpr.class)) {
                Candidate state = candidates.get(literal.getValue());
                if (state != null) {
                    state.external = true;
                }
            }
        }
        List<Violation> findings = new ArrayList<>();
        for (Candidate state : candidates.values()) {
            if (state.read && state.write && !state.external) {
                findings.add(violation(state.source, state.field, "Коллекция '" + state.field.getNameAsString()
                        + "' читается и изменяется только внутри класса в проверенных исходниках. "
                        + "Если поле не входит в API внешних наследников, ограничьте доступ до private"));
            }
        }
        return findings;
    }

    public boolean candidate(FieldDeclaration field) {
        if (!field.isProtected() || !field.isFinal() || field.isStatic() || !field.getAnnotations().isEmpty()
                || field.getVariables().size() != 1
                || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || owner.isInterface() || !owner.getAnnotations().isEmpty()) {
            return false;
        }
        VariableDeclarator variable = field.getVariable(0);
        if (!variable.getType().isClassOrInterfaceType()
                || variable.getInitializer().filter(Expression::isObjectCreationExpr).isEmpty()) {
            return false;
        }
        String type = variable.getType().asClassOrInterfaceType().getNameAsString();
        return COLLECTIONS.contains(type) && LibraryTypes.isType(variable.getType(), "java.util." + type);
    }

    public void recordAccess(Candidate state, Expression access) {
        if (state == null || state.external) {
            return;
        }
        if (!state.owner.isAncestorOf(access) || LocalTypes.findDeclaration(access).orElse(null) != state.field
                || !(access.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || call.getScope().orElse(null) != access) {
            state.external = true;
            return;
        }
        if (WRITES.contains(call.getNameAsString())) {
            state.write = true;
        } else {
            state.read = true;
        }
    }

    public static final class Candidate {
        private final SourceFile source;
        private final VariableDeclarator field;
        private final Node owner;
        private boolean external;
        private boolean read;
        private boolean write;

        public Candidate(SourceFile source, VariableDeclarator field, Node owner) {
            this.source = source;
            this.field = field;
            this.owner = owner;
        }
    }
}
