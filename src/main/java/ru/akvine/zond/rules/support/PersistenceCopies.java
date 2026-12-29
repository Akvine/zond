package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** План поверхностного копирования с доказанным источником каждого записанного поля. */
public final class PersistenceCopies {
    public record Move(String source, String destination) {
    }

    public record Copy(String type, List<Move> moves) {
    }

    private static final int MAX_FIELDS = 64;
    private final Map<MethodDeclaration, Optional<Copy>> copies = new IdentityHashMap<>();
    private final PersistenceAccessors accessors;
    private final CallGraph graph;

    public PersistenceCopies(PersistenceAccessors accessors, CallGraph graph) {
        this.accessors = accessors;
        this.graph = graph;
    }

    public Optional<Copy> find(MethodDeclaration method) {
        if (!method.getParameters().isEmpty() || !method.getType().isClassOrInterfaceType()) {
            return Optional.empty();
        }
        return copies.computeIfAbsent(method, this::describe);
    }

    public Optional<Copy> describe(MethodDeclaration method) {
        if (!(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !LocalTypes.typeName(method.getType()).equals(owner.getNameAsString())
                || !PersistenceAccessors.plain(method) || !owner.getConstructors().isEmpty()
                || !owner.getExtendedTypes().isEmpty() || Annotations.has(owner, "Entity")
                || owner.getMembers().stream().anyMatch(member -> member.isInitializerDeclaration())
                || owner.getFields().stream().filter(field -> !field.isStatic())
                        .flatMap(field -> field.getVariables().stream()).anyMatch(v -> v.getInitializer().isPresent())) {
            return Optional.empty();
        }
        List<Statement> body = method.getBody().orElseThrow().getStatements();
        if (body.size() < 3 || body.size() > MAX_FIELDS + 2
                || !body.getFirst().isExpressionStmt()
                || !(body.getFirst().asExpressionStmt().getExpression() instanceof VariableDeclarationExpr local)
                || local.getVariables().size() != 1
                || !(body.getLast() instanceof ReturnStmt result)) {
            return Optional.empty();
        }
        VariableDeclarator copy = local.getVariable(0);
        if (!(copy.getInitializer().orElse(null) instanceof ObjectCreationExpr fresh)
                || !fresh.getArguments().isEmpty() || fresh.getAnonymousClassBody().isPresent()
                || fresh.getScope().isPresent() || !fresh.getType().getNameAsString().equals(owner.getNameAsString())
                || result.getExpression().flatMap(LocalTypes::findDeclaration).orElse(null) != copy) {
            return Optional.empty();
        }
        List<Move> moves = new ArrayList<>();
        for (int i = 1; i < body.size() - 1; i++) {
            Statement statement = body.get(i);
            if (!statement.isExpressionStmt()) {
                return Optional.empty();
            }
            Optional<Move> move = move(statement.asExpressionStmt().getExpression(), copy, owner);
            if (move.isEmpty()) {
                return Optional.empty();
            }
            moves.add(move.get());
        }
        return Optional.of(new Copy(owner.getNameAsString(), List.copyOf(moves)));
    }

    public Optional<Move> move(Expression expression, VariableDeclarator copy, ClassOrInterfaceDeclaration owner) {
        if (expression instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && assignment.getTarget() instanceof FieldAccessExpr target
                && LocalTypes.findDeclaration(target.getScope()).orElse(null) == copy) {
            String name = target.getNameAsString();
            if (owner.getFieldByName(name).filter(field -> !field.isStatic() && !field.isVolatile()).isEmpty()) {
                return Optional.empty();
            }
            return source(assignment.getValue(), owner).map(field -> new Move(field, name));
        }
        if (expression instanceof MethodCallExpr call && call.getArguments().size() == 1
                && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == copy) {
            return accessor(call, owner, PersistenceAccessors.Action.WRITE)
                    .flatMap(name -> source(call.getArgument(0), owner).map(field -> new Move(field, name)));
        }
        return Optional.empty();
    }

    public Optional<String> source(Expression value, ClassOrInterfaceDeclaration owner) {
        if (value instanceof MethodCallExpr call && call.getArguments().isEmpty()
                && (call.getScope().isEmpty() || call.getScope().get().isThisExpr())) {
            return accessor(call, owner, PersistenceAccessors.Action.READ);
        }
        return PersistenceAccessors.field(value);
    }

    public Optional<String> accessor(MethodCallExpr call, ClassOrInterfaceDeclaration owner,
                                     PersistenceAccessors.Action expected) {
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.size() != 1 || targets.getFirst().getParentNode().orElse(null) != owner) {
            return Optional.empty();
        }
        return accessors.find(targets.getFirst())
                .filter(effect -> effect.action() == expected)
                .map(PersistenceAccessors.Access::field);
    }
}
