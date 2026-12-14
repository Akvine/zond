package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Доказанные связи между хранилищем ссылок и объектами для одного пути выполнения. */
public final class TaskMemory {
    private final Map<String, String> references = new HashMap<>();
    private final Map<String, String> localValues = new HashMap<>();
    private int generation;
    private final int task;

    public TaskMemory(int task) {
        this.task = task;
    }

    /** Ссылки, захваченные при запуске, общие. Содержимое обычного ThreadLocal не наследуется. */
    public TaskMemory fork(int worker) {
        TaskMemory child = new TaskMemory(worker);
        child.references.putAll(references);
        return child;
    }

    public TaskMemory copy() {
        TaskMemory copy = fork(task);
        copy.localValues.putAll(localValues);
        copy.generation = generation;
        return copy;
    }

    public void retainCommon(TaskMemory alternative) {
        references.entrySet().retainAll(alternative.references.entrySet());
        localValues.entrySet().retainAll(alternative.localValues.entrySet());
        generation = Math.max(generation, alternative.generation);
    }

    public String referencedBy(String location) {
        return location == null ? null : references.getOrDefault(location, location);
    }

    public void assign(String location, String object) {
        if (location == null) {
            return;
        }
        if (object == null || object.equals(location)) {
            references.remove(location);
        } else {
            references.put(location, object);
        }
    }

    public static boolean threadLocal(Expression scope) {
        if (scope == null) {
            return false;
        }
        if (LocalTypes.typeOf(scope).filter("ThreadLocal"::equals).isPresent()) {
            return true;
        }
        return LocalTypes.findInitializer(scope).filter(TaskMemory::withInitial).isPresent();
    }

    /** Отслеживаем захват ссылки элементом массива или прямым присваиванием в конструкторе. */
    public void constructed(String object, Expression expression, ProjectClasses classes, Function<Expression, String> resolve) {
        Expression source = Nodes.unwrap(expression);
        if (source.isArrayCreationExpr()) {
            source = source.asArrayCreationExpr().getInitializer().orElse(null);
        }
        if (source instanceof ArrayInitializerExpr array) {
            for (int i = 0; i < array.getValues().size(); i++) {
                Expression value = array.getValues().get(i);
                if (!value.isLiteralExpr()) {
                    assign(object + "[" + i + "]", resolve.apply(value));
                }
            }
            return;
        }
        if (!(source instanceof ObjectCreationExpr creation) || creation.getArguments().isEmpty()) {
            return;
        }
        ClassOrInterfaceDeclaration type = classes.find(creation.getType().getNameAsString()).orElse(null);
        if (type == null) {
            return;
        }
        List<ConstructorDeclaration> candidates = type.getConstructors().stream()
                .filter(constructor -> constructor.getParameters().size() == creation.getArguments().size()).toList();
        if (candidates.size() != 1) {
            return;
        }
        ConstructorDeclaration constructor = candidates.getFirst();
        for (Statement step : constructor.getBody().getStatements()) {
            if (!step.isExpressionStmt() || !(step.asExpressionStmt().getExpression() instanceof AssignExpr assignment)
                    || assignment.getOperator() != AssignExpr.Operator.ASSIGN
                    || !assignment.getTarget().isFieldAccessExpr()
                    || !assignment.getTarget().asFieldAccessExpr().getScope().isThisExpr()) {
                return;
            }
        }
        for (Statement step : constructor.getBody().getStatements()) {
            AssignExpr assignment = step.asExpressionStmt().getExpression().asAssignExpr();
            String field = assignment.getTarget().asFieldAccessExpr().getNameAsString();
            Expression value = Nodes.unwrap(assignment.getValue());
            String target = null;
            if (value.isNameExpr()) {
                for (int i = 0; i < constructor.getParameters().size(); i++) {
                    if (constructor.getParameter(i).getNameAsString().equals(value.asNameExpr().getNameAsString())
                            && !constructor.getParameter(i).getType().isPrimitiveType()) {
                        target = resolve.apply(creation.getArgument(i));
                    }
                }
            }
            assign(object + "." + field, target);
        }
    }

    public static boolean withInitial(Expression expression) {
        return expression instanceof MethodCallExpr call && call.getNameAsString().equals("withInitial")
                && call.getArguments().size() == 1
                && call.getScope().filter(scope -> scope.toString().equals("ThreadLocal")).isPresent();
    }

    public void setLocal(String slot, String object) {
        if (object == null) {
            localValues.remove(slot);
            generation++;
        } else {
            localValues.put(slot, object);
        }
    }

    /** У get() важен поток вызова. Сохранённая ранее ссылка по-прежнему указывает на прежний объект. */
    public String localValue(String slot, Expression initializer, Function<Expression, String> resolve) {
        if (localValues.containsKey(slot)) {
            return localValues.get(slot);
        }
        if (!withInitial(initializer)) {
            return null;
        }
        Expression supplier = initializer.asMethodCallExpr().getArgument(0);
        if (supplier instanceof LambdaExpr lambda) {
            Expression result = TaskInterleavings.composedStage(lambda).map(Nodes::unwrap).orElse(null);
            if (result == null) {
                return null;
            }
            if (!result.isObjectCreationExpr() && !result.isArrayCreationExpr()) {
                String shared = resolve.apply(result);
                if (shared != null) {
                    localValues.put(slot, shared);
                }
                return shared;
            }
        } else if (!(supplier instanceof MethodReferenceExpr ref) || !ref.getIdentifier().equals("new")) {
            return null;
        }
        String fresh = "thread@" + task + ":" + generation + ":" + slot;
        localValues.put(slot, fresh);
        return fresh;
    }

    public static boolean stableReference(VariableDeclarator variable) {
        return !variable.getType().isPrimitiveType() && !ConstantValues.isReassigned(variable);
    }
}
