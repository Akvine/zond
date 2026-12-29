package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Точные эффекты простых методов. Неизвестный эффект требует обычного обхода тела. */
public final class PersistenceAccessors {
    public enum Action {
        READ, WRITE, CLEAR, ARGUMENT, SELF, EMPTY
    }

    public record Access(Action action, String field, boolean returnsReceiver) {
    }

    private static final Set<String> CONTEXTS = Set.of("EntityManager", "Session");
    private final Map<MethodDeclaration, Optional<Access>> methods = new IdentityHashMap<>();

    public Optional<Access> find(MethodDeclaration method) {
        return methods.computeIfAbsent(method, PersistenceAccessors::describe);
    }

    public Optional<Access> resolve(MethodCallExpr call, TypeDeclaration<?> owner) {
        List<MethodDeclaration> candidates = DeclaredMembers.of(owner).methods(call.getNameAsString()).stream()
                .filter(method -> MethodCalls.matches(method, call)).toList();
        if (candidates.isEmpty()) {
            return PersistenceAccessors.generated(owner, call.getNameAsString(), call.getArguments().size());
        }
        return MethodCalls.selectOverload(call, candidates).flatMap(this::find);
    }

    public static boolean plain(MethodDeclaration method) {
        return method.getBody().isPresent() && !method.isNative() && !method.isStatic()
                && !method.isSynchronized() && !method.isAbstract()
                && !CONTEXTS.contains(LocalTypes.typeName(method.getType()))
                && method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                && (owner.isClassOrInterfaceDeclaration() || owner.isRecordDeclaration())
                && !TransactionScopes.isAsync(method) && !TransactionScopes.containerManaged(method)
                && TransactionalAnnotations.transactionOf(method).isEmpty();
    }

    public static Optional<Access> describe(MethodDeclaration method) {
        if (method.getBody().isEmpty()) {
            return Optional.empty();
        }
        List<Statement> body = method.getBody().get().getStatements();
        if (body.size() > 2 || method.getParameters().size() > 1 || !plain(method)) {
            return Optional.empty();
        }
        if (body.isEmpty()) {
            return Optional.of(new Access(Action.EMPTY, "", false));
        }
        if (body.getFirst() instanceof ReturnStmt result) {
            if (body.size() != 1 || result.getExpression().isEmpty()) {
                return Optional.empty();
            }
            Expression value = Nodes.unwrap(result.getExpression().get());
            if (self(value)) {
                return Optional.of(new Access(Action.SELF, "", true));
            }
            if (argument(method, value)) {
                return Optional.of(new Access(Action.ARGUMENT, "", false));
            }
            return field(value).map(name -> new Access(Action.READ, name, false));
        }
        boolean chained = body.size() == 2;
        if (chained && !returnsSelf(body.getLast())) {
            return Optional.empty();
        }
        if (!body.getFirst().isExpressionStmt()
                || !(body.getFirst().asExpressionStmt().getExpression() instanceof AssignExpr assignment)
                || assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
            return Optional.empty();
        }
        Expression value = Nodes.unwrap(assignment.getValue());
        if (!value.isNullLiteralExpr() && !argument(method, value)) {
            return Optional.empty();
        }
        Action action = value.isNullLiteralExpr() ? Action.CLEAR : Action.WRITE;
        return field(assignment.getTarget()).map(name -> new Access(action, name, chained));
    }

    public static Optional<String> field(Expression expression) {
        if (expression instanceof FieldAccessExpr access && !self(access.getScope())) {
            return Optional.empty();
        }
        Node declared = LocalTypes.findDeclaration(expression).orElse(null);
        if (declared instanceof Parameter component && component.getParentNode().orElse(null) instanceof RecordDeclaration
                && !CONTEXTS.contains(LocalTypes.typeName(component.getType()))) {
            return Optional.of(component.getNameAsString());
        }
        if (declared instanceof VariableDeclarator member
                && member.getParentNode().orElse(null) instanceof FieldDeclaration owner
                && !owner.isStatic() && !owner.isVolatile()
                && !CONTEXTS.contains(LocalTypes.typeName(member.getType()))) {
            return Optional.of(member.getNameAsString());
        }
        return Optional.empty();
    }

    public static Optional<Access> generated(TypeDeclaration<?> owner, String method, int arity) {
        if (arity > 1 || DeclaredMembers.of(owner).methods(method).stream()
                .anyMatch(candidate -> ReturnContracts.accepts(candidate, arity))) {
            return Optional.empty();
        }
        if (owner instanceof RecordDeclaration record && arity == 0) {
            return record.getParameters().stream().filter(parameter -> parameter.getNameAsString().equals(method))
                    .findFirst().map(parameter -> new Access(Action.READ, method, false));
        }
        LombokAccessors generated = LombokAccessors.of(owner);
        if (arity == 0) {
            return generated.readField(method).map(field -> new Access(Action.READ, field, false));
        }
        return generated.writtenField(method).map(field -> new Access(Action.WRITE, field, generated.chainedSetter(method)));
    }

    private static boolean returnsSelf(Statement statement) {
        return statement instanceof ReturnStmt result
                && result.getExpression().map(Nodes::unwrap).filter(PersistenceAccessors::self).isPresent();
    }

    private static boolean self(Expression expression) {
        return expression instanceof ThisExpr self && self.getTypeName().isEmpty();
    }

    private static boolean argument(MethodDeclaration target, Expression expression) {
        if (!expression.isNameExpr() || target.getParameters().size() != 1) {
            return false;
        }
        Parameter first = target.getParameter(0);
        return !first.isVarArgs() && LocalTypes.findDeclaration(expression).orElse(null) == first;
    }
}
