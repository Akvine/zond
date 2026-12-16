package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

@Component
public class DroppedArgumentRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.DROPPED_ARGUMENT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет потерянные аргументы при заполнении одноимённых полей и вызове перегруженных конструкторов";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public List<Violation> check(SourceFile file) {
        List<Violation> violations = new ArrayList<>();
        for (AssignExpr assignment : file.nodesOf(AssignExpr.class)) {
            if (assignment.getOperator() == AssignExpr.Operator.ASSIGN
                    && assignment.getTarget() instanceof FieldAccessExpr target && target.getScope().isThisExpr()
                    && target.getScope().asThisExpr().getTypeName().isEmpty()) {
                checkAssignment(file, assignment, target, violations);
            }
        }
        for (ExplicitConstructorInvocationStmt call : file.nodesOf(ExplicitConstructorInvocationStmt.class)) {
            if (call.isThis()) {
                checkForwarding(file, call, call.getArguments(), violations);
            }
        }
        for (ObjectCreationExpr call : file.nodesOf(ObjectCreationExpr.class)) {
            if (call.getAnonymousClassBody().isEmpty() && call.getType().getScope().isEmpty()
                    && call.getArguments().stream().anyMatch(Expression::isLiteralExpr)) {
                checkForwarding(file, call, call.getArguments(), violations);
            }
        }
        return violations;
    }

    // Копирование из одноимённого входа ожидаемо только при совпадении типа и имени поля.
    public void checkAssignment(SourceFile file, AssignExpr assignment, FieldAccessExpr target,
                                List<Violation> violations) {
        Expression value = Nodes.unwrap(assignment.getValue());
        if (!value.isNameExpr() && !(value instanceof FieldAccessExpr access && access.getScope().isThisExpr())) {
            return;
        }
        String name = target.getNameAsString();
        if (value instanceof NameExpr reference && reference.getNameAsString().equals(name)) {
            return;
        }
        CallableDeclaration<?> caller = enclosingCaller(assignment);
        if (caller == null || caller.getParameterByName(name).isEmpty()) {
            return;
        }
        Parameter input = caller.getParameterByName(name).get();
        if (input.isVarArgs() || referenced(caller, name)) {
            return;
        }
        VariableDeclarator field = LocalTypes.findField(target, name).orElse(null);
        Node source = LocalTypes.findDeclaration(value).orElse(null);
        if (field == null || !field.getType().equals(input.getType()) || !alternativeInput(source, input)) {
            return;
        }
        violations.add(violation(file, assignment, "Параметр '" + name + "' не используется. В одноимённое поле "
                + "записывается '" + value + "'. Проверьте, не перепутаны ли значения")
                .withConfidence(Confidence.PROBABLE));
    }

    public boolean alternativeInput(Node source, Parameter input) {
        if (source instanceof Parameter other) {
            return !other.isVarArgs() && other.getType().equals(input.getType())
                    && !other.getNameAsString().equals(input.getNameAsString());
        }
        return source instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration
                && variable.getType().equals(input.getType())
                && !variable.getNameAsString().equals(input.getNameAsString());
    }

    public void checkForwarding(SourceFile file, Node call, List<Expression> arguments, List<Violation> violations) {
        CallableDeclaration<?> caller = enclosingCaller(call);
        if (caller == null || !(caller.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
            return;
        }
        if (call instanceof ObjectCreationExpr creation && (!(caller instanceof MethodDeclaration factory)
                || !factory.isStatic() || !creation.getType().getNameAsString().equals(owner.getNameAsString()))) {
            return;
        }

        // При неоднозначной перегрузке или varargs нельзя надёжно сопоставить позиции и параметры.
        List<ConstructorDeclaration> targets = owner.getConstructors().stream()
                .filter(constructor -> constructor != caller && accepts(constructor, arguments.size())).toList();
        if (targets.size() != 1 || targets.getFirst().getParameters().stream().anyMatch(Parameter::isVarArgs)) {
            return;
        }
        ConstructorDeclaration target = targets.getFirst();
        List<String> dropped = new ArrayList<>();
        for (int i = 0; i < arguments.size(); i++) {
            Expression argument = Nodes.unwrap(arguments.get(i));
            if (!argument.isLiteralExpr()) {
                continue;
            }
            Parameter slot = target.getParameter(i);
            String name = slot.getNameAsString();
            if (caller.getParameterByName(name).filter(input -> !input.isVarArgs()
                    && input.getType().equals(slot.getType())).isPresent() && !referenced(caller, name)) {
                dropped.add(name);
            }
        }
        if (!dropped.isEmpty()) {
            violations.add(violation(file, call, "В конструктор переданы константы вместо неиспользуемых "
                    + "одноимённых параметров (" + String.join(", ", dropped) + "). Проверьте передачу аргументов")
                    .withConfidence(Confidence.PROBABLE));
        }
    }

    public boolean accepts(ConstructorDeclaration constructor, int count) {
        int arity = constructor.getParameters().size();
        return arity == count || arity > 0 && constructor.getParameter(arity - 1).isVarArgs() && count >= arity - 1;
    }

    public CallableDeclaration<?> enclosingCaller(Node site) {
        Node enclosing = Nodes.enclosingCallable(site).orElse(null);
        if (!(enclosing instanceof CallableDeclaration<?> caller) || caller.getParameters().isEmpty()
                || Nodes.isInNestedScope(site, caller) || caller.isAnnotationPresent("Deprecated")
                || caller.isAnnotationPresent("Override")
                || caller instanceof MethodDeclaration method && method.isPrivate()) {
            return null;
        }
        return caller;
    }

    public boolean referenced(CallableDeclaration<?> caller, String name) {
        return caller.findFirst(NameExpr.class, use -> use.getNameAsString().equals(name)).isPresent();
    }
}
