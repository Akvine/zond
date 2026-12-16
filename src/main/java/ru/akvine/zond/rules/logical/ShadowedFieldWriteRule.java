package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.SyntaxRule;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

@Component
public class ShadowedFieldWriteRule extends SyntaxRule {
    public record Write(Expression operation, NameExpr target) {}

    @Override
    public String code() {
        return RuleCodes.SHADOWED_FIELD_WRITE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет потерянные присваивания параметру, который скрывает изменяемое поле объекта";
    }

    @Override
    public List<Violation> check(SourceFile source) {
        Map<CallableDeclaration<?>, List<Write>> byMethod = new IdentityHashMap<>();
        for (ExpressionStmt statement : source.nodesOf(ExpressionStmt.class)) {
            Expression operation = statement.getExpression();
            NameExpr target = targetOf(operation);
            if (target == null || !(Nodes.enclosingCallable(statement).orElse(null) instanceof CallableDeclaration<?> owner)
                    || owner instanceof MethodDeclaration method && method.isStatic()
                    || Nodes.isInNestedScope(statement, owner) || !shadowsField(owner, target.getNameAsString())) {
                continue;
            }
            byMethod.computeIfAbsent(owner, key -> new ArrayList<>()).add(new Write(operation, target));
        }
        List<Violation> findings = new ArrayList<>();
        byMethod.forEach((owner, candidates) -> {
            Set<String> names = new HashSet<>();
            candidates.forEach(write -> names.add(write.target().getNameAsString()));
            Set<Node> unused = ReachingDefinitions.unreadWrites(owner, names);
            for (Write candidate : candidates) {
                if (unused.contains(candidate.operation())) {
                    String name = candidate.target().getNameAsString();
                    findings.add(violation(source, candidate.target(),
                            "Присваивание меняет параметр '" + name + "'. Записанное значение не читается. "
                                    + "Проверьте, должно ли обновляться поле 'this." + name + "'.")
                            .withEvidence(FindingEvidence.at(candidate.target(), FindingEvidence.Kind.FLOW, List.of())));
                }
            }
        });
        findings.sort(Comparator.comparingInt(Violation::line));
        return findings;
    }

    public NameExpr targetOf(Expression operation) {
        if (operation instanceof AssignExpr assignment && Nodes.unwrap(assignment.getTarget()) instanceof NameExpr target) {
            Expression value = Nodes.unwrap(assignment.getValue());
            if (assignment.getOperator() == AssignExpr.Operator.ASSIGN
                    && (value.isNullLiteralExpr() || value.equals(target))) {
                return null;
            }
            return target;
        }
        if (operation instanceof UnaryExpr update && ReachingDefinitions.isUpdate(update)
                && Nodes.unwrap(update.getExpression()) instanceof NameExpr target) {
            return target;
        }
        return null;
    }

    public boolean shadowsField(CallableDeclaration<?> owner, String name) {
        Parameter parameter = owner.getParameterByName(name).orElse(null);
        if (parameter == null || parameter.isVarArgs()
                || !(owner.getParentNode().orElse(null) instanceof TypeDeclaration<?> declaringType)) {
            return false;
        }
        FieldDeclaration field = declaringType.getFieldByName(name).orElse(null);
        if (field == null || field.isFinal() || field.isStatic()) {
            return false;
        }
        for (VariableDeclarator variable : field.getVariables()) {
            if (variable.getNameAsString().equals(name) && compatible(parameter.getType(), variable.getType())) {
                return true;
            }
        }
        return false;
    }

    public boolean compatible(Type parameter, Type field) {
        if (parameter.equals(field)) {
            return true;
        }
        if (!parameter.isPrimitiveType() || !field.isPrimitiveType()) {
            return false;
        }
        return switch (parameter.asPrimitiveType().getType()) {
            case BYTE -> Set.of("short", "int", "long").contains(field.asString());
            case CHAR, SHORT -> Set.of("int", "long").contains(field.asString());
            case INT -> "long".equals(field.asString());
            case FLOAT -> "double".equals(field.asString());
            default -> false;
        };
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
