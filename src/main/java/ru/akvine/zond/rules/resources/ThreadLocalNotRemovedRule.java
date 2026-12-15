package ru.akvine.zond.rules.resources;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class ThreadLocalNotRemovedRule extends AbstractRule {
    private static final Set<String> INSERT = Set.of("put", "add", "push", "offer", "addFirst", "addLast");
    private static final Set<String> DELETE = Set.of("remove", "pop", "poll", "removeFirst", "removeLast");
    private static final Set<String> THREAD_LOCAL_TYPES = Set.of("ThreadLocal", "InheritableThreadLocal");

    @Override
    public String code() {
        return RuleCodes.THREAD_LOCAL_NOT_REMOVED_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет ThreadLocal, в который пишут, но который нигде не очищают";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<MethodCallExpr> calls = sourceFile.findAll(MethodCallExpr.class);
        List<Violation> violations = new ArrayList<>();

        for (FieldDeclaration field : sourceFile.nodesOf(FieldDeclaration.class)) {
            for (VariableDeclarator variable : field.getVariables()) {
                if (!THREAD_LOCAL_TYPES.contains(LocalTypes.typeName(variable.getType()))) {
                    continue;
                }

                if (field.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner) {
                    inspect(sourceFile, calls, new Context(variable, owner), violations);
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.RESOURCE;
    }

    public void inspect(SourceFile file, List<MethodCallExpr> calls, Context context, List<Violation> violations) {
        boolean written = false;
        for (MethodCallExpr call : calls) {
            String method = call.getNameAsString();
            if ((method.equals("remove") || method.equals("set"))
                    && call.getScope().filter(context::referencesField).isPresent()) {
                if (method.equals("remove") && call.getArguments().isEmpty()) {
                    return;
                }
                written |= method.equals("set") && call.getArguments().size() == 1;
            }
        }
        VariableDeclarator field = context.field();
        if (written || context.automaticallyInitialized() && context.registryUsed(calls)) {
            String action = written ? "заполняется через set" : "хранит изменяемую коллекцию после удаления элементов";
            violations.add(violation(file, field, "ThreadLocal '" + field.getNameAsString() + "' " + action
                    + ". Поток из пула сохранит значение до следующей задачи. Вызовите remove() у ThreadLocal"
                    + " после завершения работы"));
        }
    }

    public record Context(VariableDeclarator field, TypeDeclaration<?> owner) {
        public boolean referencesField(Expression expression) {
            Expression value = original(expression);
            if (value.isFieldAccessExpr()) {
                Expression scope = value.asFieldAccessExpr().getScope();
                if (scope.isNameExpr() && scope.asNameExpr().getNameAsString().equals(owner.getNameAsString())
                        && LocalTypes.findDeclaration(scope).isEmpty()) {
                    return value.asFieldAccessExpr().getNameAsString().equals(field.getNameAsString());
                }
            }
            return LocalTypes.findDeclaration(value).orElse(null) == field;
        }

        public Expression original(Expression expression) {
            return LocalTypes.stableLocal(expression).flatMap(VariableDeclarator::getInitializer)
                    .map(Nodes::unwrap).orElse(Nodes.unwrap(expression));
        }

        public boolean automaticallyInitialized() {
            Expression initializer = field.getInitializer().map(Nodes::unwrap).orElse(null);
            return initializer instanceof MethodCallExpr call && call.getNameAsString().equals("withInitial")
                    || initializer instanceof ObjectCreationExpr creation
                    && creation.getAnonymousClassBody().stream().flatMap(List::stream)
                    .anyMatch(member -> member instanceof MethodDeclaration method
                            && method.getNameAsString().equals("initialValue") && method.getParameters().isEmpty());
        }

        public boolean readsField(Expression value) {
            return value instanceof MethodCallExpr call && call.getNameAsString().equals("get")
                    && call.getArguments().isEmpty() && call.getScope().filter(this::referencesField).isPresent();
        }

        public Set<String> accessors() {
            Set<String> names = new HashSet<>();
            for (MethodDeclaration method : owner.getMethods()) {
                if (!method.getParameters().isEmpty() || method.getBody().isEmpty()
                        || method.getBody().get().getStatements().size() != 1) {
                    continue;
                }
                if (method.getBody().get().getStatement(0) instanceof ReturnStmt result
                        && result.getExpression().map(this::original).filter(this::readsField).isPresent()) {
                    names.add(method.getNameAsString());
                }
            }
            return names;
        }

        public boolean registryUsed(List<MethodCallExpr> calls) {
            Set<String> getters = accessors();
            boolean added = false;
            boolean removed = false;
            for (MethodCallExpr call : calls) {
                String operation = call.getNameAsString();
                if (!INSERT.contains(operation) && !DELETE.contains(operation) && !"clear".equals(operation)) {
                    continue;
                }
                Expression receiver = call.getScope().map(this::original).orElse(null);
                if (!readsField(receiver) && !viaAccessor(receiver, getters)) {
                    continue;
                }
                if (operation.equals("clear")) {
                    return false;
                }
                added |= INSERT.contains(operation);
                removed |= DELETE.contains(operation);
            }
            return added && removed;
        }

        public boolean viaAccessor(Expression value, Set<String> getters) {
            if (!(value instanceof MethodCallExpr call) || !getters.contains(call.getNameAsString())
                    || !call.getArguments().isEmpty() || call.findAncestor(TypeDeclaration.class).orElse(null) != owner) {
                return false;
            }
            return call.getScope().isEmpty() || call.getScope().get().isThisExpr();
        }
    }
}
