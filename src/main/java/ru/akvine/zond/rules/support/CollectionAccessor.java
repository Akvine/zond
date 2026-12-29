package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

/** Повторно полученная коллекция связана с первой только при чтении того же поля у того же экземпляра. */
public record CollectionAccessor(Expression owner, String getter, String property) {
    public static boolean unchanged(Expression before, Expression after, Node proof, Node use) {
        if (!(before instanceof MethodCallExpr first) || !(after instanceof MethodCallExpr second)
                || first.getScope().isEmpty() || second.getScope().isEmpty()
                || !first.getNameAsString().equals(second.getNameAsString())
                || !first.getArguments().isEmpty() || !second.getArguments().isEmpty()) {
            return false;
        }
        Expression scope = first.getScope().get();
        if (!CollectionChanges.same(scope, second.getScope().get())) {
            return false;
        }
        TypeDeclaration<?> declaration = LocalTypes.typeOf(scope)
                .flatMap(type -> ProjectDeclarations.of(scope).find(type, scope)).orElse(null);
        String getter = first.getNameAsString();
        String property = PropertyAccess.readProperty(first).orElse(getter);
        if (!direct(declaration, getter, property)) {
            return false;
        }
        CollectionAccessor read = new CollectionAccessor(scope, getter, property);
        Node method = Nodes.enclosingCallable(use).orElse(null);
        if (method == null) {
            return false;
        }
        return method.findFirst(MethodCallExpr.class, call -> Evidence.between(proof, call, use)
                        && read.mayChange(call)).isEmpty()
                && method.findFirst(AssignExpr.class, assignment -> Evidence.between(proof, assignment, use)
                        && read.isField(assignment.getTarget())).isEmpty();
    }

    public static boolean direct(TypeDeclaration<?> declaration, String getter, String property) {
        if (declaration instanceof ClassOrInterfaceDeclaration type) {
            return DirectProperties.directGetter(type, property, getter);
        }
        return declaration instanceof RecordDeclaration record && record.getMethodsByName(getter).isEmpty()
                && record.getParameters().stream().anyMatch(component -> component.getNameAsString().equals(getter));
    }

    public boolean mayChange(MethodCallExpr call) {
        if (call.getScope().isPresent()) {
            Expression receiver = call.getScope().get();
            if (refersToOwner(receiver)) {
                return !call.getNameAsString().equals(getter) || !call.getArguments().isEmpty();
            }
            if (refersToList(receiver)) {
                return true;
            }
        }
        return call.getArguments().stream().anyMatch(argument -> refersToOwner(argument) || refersToList(argument));
    }

    public boolean refersToOwner(Expression other) {
        Node root = LocalTypes.aliasRoot(owner).orElse(null);
        return root != null && LocalTypes.aliasRoot(other).orElse(null) == root;
    }

    public boolean refersToList(Expression value) {
        Expression source = LocalTypes.initialExpression(value);
        return isField(source) || source instanceof MethodCallExpr read && read.getNameAsString().equals(getter)
                && read.getArguments().isEmpty() && read.getScope().filter(this::refersToOwner).isPresent();
    }

    public boolean isField(Expression value) {
        return value instanceof FieldAccessExpr field && field.getNameAsString().equals(property)
                && refersToOwner(field.getScope());
    }
}
