package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.SyntaxRule;
import ru.akvine.zond.rules.support.FieldStyle;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class EffectivelyFinalFieldRule extends SyntaxRule {
    private static final Set<String> MAPPED_ACCESSORS = Set.of("JsonProperty", "JsonGetter", "JsonDeserialize",
            "XmlElement", "XmlAttribute", "XmlElementWrapper", "XmlValue", "Id", "Column", "Embedded",
            "OneToOne", "OneToMany", "ManyToOne", "ManyToMany");

    @Override
    public String code() {
        return RuleCodes.EFFECTIVELY_FINAL_FIELD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет приватные поля, получающие значение только при создании объекта";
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
        for (ClassOrInterfaceDeclaration owner : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            if (!FieldStyle.eligible(owner)) {
                continue;
            }
            for (FieldDeclaration field : owner.getFields()) {
                if (field.isPrivate() && !field.isStatic() && !field.isFinal() && FieldStyle.eligible(field)) {
                    candidates.add(field.getVariable(0));
                }
            }
        }
        if (candidates.isEmpty()) {
            return List.of();
        }
        List<Violation> violations = new ArrayList<>();
        Map<String, List<Expression>> references = FieldStyle.references(sourceFile, candidates);
        Set<ConstructorDeclaration> earlyReturns = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ReturnStmt statement : sourceFile.nodesOf(ReturnStmt.class)) {
            if (Nodes.enclosingCallable(statement).orElse(null) instanceof ConstructorDeclaration constructor) {
                earlyReturns.add(constructor);
            }
        }
        for (VariableDeclarator field : candidates) {
            String name = field.getNameAsString();
            if (assignedOnce(field, references.get(name), earlyReturns)) {
                violations.add(violation(sourceFile, field, "Поле '" + name
                        + "' получает значение только при создании объекта. Модификатор final защитит от повторного присваивания"));
            }
        }
        return violations;
    }

    public boolean assignedOnce(VariableDeclarator field, List<Expression> references,
                                Set<ConstructorDeclaration> earlyReturns) {
        boolean initialized = field.getInitializer().isPresent();
        if (field.getInitializer().filter(Expression::isNullLiteralExpr).isPresent()) {
            return false;
        }
        Map<ConstructorDeclaration, AssignExpr> assignments = new IdentityHashMap<>();
        List<Expression> reads = new ArrayList<>();
        for (Expression reference : references) {
            Expression use = reference;
            while (use.getParentNode().orElse(null) instanceof EnclosedExpr parentheses) {
                use = parentheses;
            }
            Node parent = use.getParentNode().orElse(null);
            boolean assignment = parent instanceof AssignExpr assign && assign.getTarget() == use;
            boolean increment = parent instanceof UnaryExpr unary && switch (unary.getOperator()) {
                case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
                default -> false;
            };
            if ((assignment || increment) && reference instanceof FieldAccessExpr access
                    && (!access.getScope().isThisExpr() || access.getScope().asThisExpr().getTypeName().isPresent())) {
                // other.field и Outer.this.field могут изменить это же поле через другую ссылку.
                return false;
            }
            if (LocalTypes.findDeclaration(reference).orElse(null) != field) {
                continue;
            }
            if (increment || initialized && assignment) {
                return false;
            }
            if (assignment) {
                AssignExpr write = (AssignExpr) parent;
                ConstructorDeclaration writer = directConstructorWrite(write);
                if (writer == null || earlyReturns.contains(writer) || assignments.put(writer, write) != null) {
                    return false;
                }
            } else if (mappedAccessor(reference)) {
                return false;
            } else {
                reads.add(reference);
            }
        }
        if (reads.isEmpty()) {
            return false;
        }
        if (initialized) {
            return true;
        }
        if (assignments.isEmpty() || !(field.getParentNode().flatMap(Node::getParentNode).orElse(null)
                instanceof ClassOrInterfaceDeclaration owner)) {
            return false;
        }
        return owner.getConstructors().stream().allMatch(constructor -> assignments.containsKey(constructor)
                || delegates(constructor)) && reads.stream().noneMatch(read -> prematureRead(read, assignments));
    }

    // У сериализатора описание свойства может быть только на геттере.
    // Проверяем прочитанное поле, так как внешнее имя свойства может отличаться.
    public boolean mappedAccessor(Expression read) {
        return Nodes.enclosingCallable(read).orElse(null) instanceof MethodDeclaration method
                && method.getParameters().isEmpty() && !method.getType().isVoidType()
                && method.getAnnotations().stream()
                .anyMatch(annotation -> MAPPED_ACCESSORS.contains(annotation.getName().getIdentifier()));
    }

    // До присваивания у обычного поля есть значение по умолчанию. После добавления final
    // чтение этого значения в конструкторе или инициализаторе приведёт к ошибке компиляции.
    public boolean prematureRead(Expression read, Map<ConstructorDeclaration, AssignExpr> assignments) {
        for (Node node = read; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof ConstructorDeclaration constructor) {
                AssignExpr write = assignments.get(constructor);
                return write != null && (read.getBegin().isEmpty() || write.getEnd().isEmpty()
                        || !read.getBegin().get().isAfter(write.getEnd().get()));
            }
            if (node instanceof FieldDeclaration || node instanceof InitializerDeclaration) {
                return true;
            }
            if (node instanceof ClassOrInterfaceDeclaration) {
                break;
            }
        }
        return false;
    }

    public ConstructorDeclaration directConstructorWrite(AssignExpr assignment) {
        if (assignment.getOperator() != AssignExpr.Operator.ASSIGN
                || !(assignment.getParentNode().orElse(null) instanceof ExpressionStmt statement)
                || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)
                || !(block.getParentNode().orElse(null) instanceof ConstructorDeclaration constructor)
                || delegates(constructor)) {
            return null;
        }
        return constructor;
    }

    public boolean delegates(ConstructorDeclaration constructor) {
        BlockStmt body = constructor.getBody();
        return !body.getStatements().isEmpty()
                && body.getStatement(0) instanceof ExplicitConstructorInvocationStmt call && call.isThis();
    }
}
