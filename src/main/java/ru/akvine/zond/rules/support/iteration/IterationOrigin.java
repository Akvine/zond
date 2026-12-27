package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

/** Путь к коллекции от конкретного объявления. Совпадающие имена в разных объектах не объединяются. */
public record IterationOrigin(Node owner, String path) {
    public static IterationOrigin of(Node root) {
        return resolve(root, 0);
    }

    private static IterationOrigin resolve(Node node, int depth) {
        if (depth < 6 && node instanceof Expression expression) {
            Expression value = Nodes.unwrap(expression);
            Node local = LocalTypes.aliasRoot(value).orElse(null);
            if (local != null) {
                return new IterationOrigin(local, "");
            }
            if (value instanceof FieldAccessExpr field) {
                return resolve(field.getScope(), depth + 1).member(field.getNameAsString());
            }
            if (value instanceof MethodCallExpr call && call.getArguments().isEmpty() && call.getScope().isPresent()) {
                Expression receiver = call.getScope().get();
                String name = accessor(receiver, call.getNameAsString());
                if (name != null) {
                    return resolve(receiver, depth + 1).member(name);
                }
            }
        }
        return new IterationOrigin(node, "");
    }

    public boolean unchanged(Node guard, Node use) {
        if (path.isEmpty() && !ConstantValues.isReassigned(owner)
                && owner.getParentNode().filter(FieldDeclaration.class::isInstance).isEmpty()) {
            return true;
        }
        Node scope = Nodes.enclosingCallable(use).orElse(null);
        return scope == null || scope.findFirst(AssignExpr.class, change ->
                IterationGuards.earlier(guard, change) && IterationGuards.earlier(change, use)
                        && replaces(IterationOrigin.of(change.getTarget()))).isEmpty();
    }

    private boolean replaces(IterationOrigin assigned) {
        return owner == assigned.owner && (path.equals(assigned.path) || path.startsWith(assigned.path + "."));
    }

    public IterationOrigin member(String name) {
        return new IterationOrigin(owner, path + "." + name);
    }

    /** Только компонент записи или непереопределяемое чтение final-поля. Повторный запрос может вернуть новую коллекцию. */
    private static String accessor(Expression receiver, String name) {
        TypeDeclaration<?> type = LocalTypes.typeOf(receiver)
                .flatMap(simple -> ProjectDeclarations.of(receiver).find(simple, receiver)).orElse(null);
        if (type == null) {
            return null;
        }
        DeclaredMembers members = DeclaredMembers.of(type);
        List<MethodDeclaration> overloads = members.methods(name);
        boolean record = type instanceof RecordDeclaration;
        for (MethodDeclaration method : overloads) {
            if (!method.getParameters().isEmpty()) {
                continue;
            }
            if (!(record || method.isPrivate() || method.isFinal()
                    || type.isClassOrInterfaceDeclaration() && type.asClassOrInterfaceDeclaration().isFinal())
                    || method.isStatic() || method.getBody().isEmpty() || method.getBody().get().getStatements().size() != 1
                    || !(method.getBody().get().getStatement(0) instanceof ReturnStmt result)) {
                return null;
            }
            Expression value = result.getExpression().map(Nodes::unwrap).orElse(null);
            if (value == null || !value.isNameExpr()
                    && !(value instanceof FieldAccessExpr field && field.getScope().isThisExpr())) {
                return null;
            }
            String field = value.isNameExpr() ? value.asNameExpr().getNameAsString()
                    : value.asFieldAccessExpr().getNameAsString();
            if (members.field(field).flatMap(Node::getParentNode)
                    .filter(parent -> parent instanceof FieldDeclaration declaration && declaration.isFinal()).isPresent()) {
                return field;
            }
            return component(type, field);
        }
        return component(type, name);
    }

    private static String component(TypeDeclaration<?> owner, String name) {
        if (owner instanceof RecordDeclaration record) {
            for (Parameter component : record.getParameters()) {
                if (component.getNameAsString().equals(name)) {
                    return name;
                }
            }
        }
        return null;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof IterationOrigin source && source.owner == owner && path.equals(source.path);
    }

    @Override
    public int hashCode() {
        return 31 * System.identityHashCode(owner) + path.hashCode();
    }
}
