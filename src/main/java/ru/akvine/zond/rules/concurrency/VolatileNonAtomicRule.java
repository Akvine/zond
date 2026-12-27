package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.SerialTaskWriters;
import ru.akvine.zond.rules.support.concurrent.PoolFactories;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class VolatileNonAtomicRule extends AbstractRule implements ProjectRule {

    @Override
    public String code() {
        return RuleCodes.VOLATILE_NON_ATOMIC_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет неатомарные операции над volatile-полями: ++, +=, x = x + 1";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return checkProject(List.of(sourceFile));
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        PoolFactories factories = new PoolFactories(ProjectClasses.of(sourceFiles));
        return sourceFiles.stream().flatMap(file -> check(file, factories).stream()).toList();
    }

    private List<Violation> check(SourceFile sourceFile, PoolFactories factories) {
        List<Violation> violations = new ArrayList<>();
        Map<VariableDeclarator, SerialTaskWriters.Execution> executions = new IdentityHashMap<>();

        for (UnaryExpr unary : sourceFile.nodesOf(UnaryExpr.class)) {
            boolean changes = unary.getOperator().name().endsWith("INCREMENT")
                    || unary.getOperator().name().endsWith("DECREMENT");
            if (changes) {
                checkUpdate(sourceFile, unary.getExpression(), unary, executions, factories).ifPresent(violations::add);
            }
        }

        for (AssignExpr assign : sourceFile.nodesOf(AssignExpr.class)) {
            // x += 1 либо x = x + 1: новое значение зависит от старого
            boolean readsItself = assign.getOperator() != AssignExpr.Operator.ASSIGN || readsField(assign);
            if (readsItself) {
                checkUpdate(sourceFile, assign.getTarget(), assign, executions, factories).ifPresent(violations::add);
            }
        }

        violations.sort(Comparator.comparingInt(Violation::line));
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CONCURRENCY;
    }

    private Optional<Violation> checkUpdate(SourceFile file, Expression target, Expression operation,
                                            Map<VariableDeclarator, SerialTaskWriters.Execution> executions,
                                            PoolFactories factories) {
        if (!(LocalTypes.findDeclaration(target).orElse(null) instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || !field.isVolatile() || isSynchronized(operation)) {
            return Optional.empty();
        }
        SerialTaskWriters.Execution execution = executions.computeIfAbsent(variable, key ->
                SerialTaskWriters.execution(file, key, factories));
        if (execution == SerialTaskWriters.Execution.SINGLE_WORKER) {
            return Optional.empty();
        }
        if (execution == SerialTaskWriters.Execution.NAMED_FACTORY) {
            return Optional.of(violation(file, operation, "Записи в '" + variable.getNameAsString()
                    + "' найдены только в задачах одного исполнителя. Проверьте контракт его фабрики."
                    + " При гарантии одного рабочего потока для этих записей дополнительная синхронизация не требуется.")
                    .withConfidence(Confidence.SUSPICION));
        }
        return Optional.of(violation(file, operation,
                "Неатомарная операция '" + operation + "' над volatile-полем. При конкурентной записи"
                        + " возможно потерянное обновление. Используйте атомарный счётчик или синхронизацию."));
    }

    private boolean isSynchronized(Node node) {
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof SynchronizedStmt
                    || (current instanceof MethodDeclaration method && method.isSynchronized())) {
                return true;
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    // В правой части стоит само поле, а не параметр с тем же именем: this.timer = timer - простая запись
    private boolean readsField(AssignExpr assign) {
        Optional<Node> field = LocalTypes.findDeclaration(assign.getTarget());
        if (field.isEmpty()) {
            return false;
        }
        return assign.getValue().findAll(Expression.class).stream()
                .filter(value -> value.isNameExpr()
                        || value.isFieldAccessExpr() && value.asFieldAccessExpr().getScope().isThisExpr())
                .anyMatch(value -> LocalTypes.findDeclaration(value).filter(found -> found == field.get()).isPresent());
    }
}
