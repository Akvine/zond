package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.BeanScopes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Идентичность издателя, свойства и переданного слушателя учитывается независимо. */
public final class ListenerLifecycle {
    private static final String PROPERTY = "java.beans.PropertyChangeSupport";
    private static final String VETO = "java.beans.VetoableChangeSupport";
    private static final String SWING = "javax.swing.event.SwingPropertyChangeSupport";

    private ListenerLifecycle() {
    }

    public record Subscription(MethodCallExpr call, Node publisher, Expression listener) {
        public boolean sameEvent(Subscription other) {
            if (publisher != other.publisher() || call.getArguments().size() != other.call().getArguments().size()) {
                return false;
            }
            if (call.getArguments().size() == 1) {
                return true;
            }
            Expression property = call.getArgument(0);
            Expression next = other.call().getArgument(0);
            Object name = ConstantValues.evaluate(property).orElse(null);
            if (name instanceof String) {
                return name.equals(ConstantValues.evaluate(next).orElse(null));
            }
            Node id = ReferenceOrigins.identity(property);
            return id != null && id == ReferenceOrigins.identity(next);
        }
    }

    public static void removals(Review scan) {
        Map<Node, List<Subscription>> additions = index(scan, true);
        index(scan, false).forEach((publisher, removes) -> {
            List<Subscription> registrations = additions.getOrDefault(publisher, List.of());
            for (Subscription remove : removes) {
                for (Subscription add : registrations) {
                    if (add.sameEvent(remove) && freshCallback(add, remove)) {
                        scan.report(remove.call(), "Повторная запись лямбды или ссылки на метод не гарантирует "
                                + "тот же экземпляр слушателя. Сохраните его при подписке и передайте при отписке");
                        break;
                    }
                }
            }
        });
    }

    public static void retained(Review scan) {
        Map<Node, List<Subscription>> removals = index(scan, false);
        index(scan, true).forEach((publisher, adds) -> {
            if (!(publisher instanceof VariableDeclarator variable)
                    || !(variable.getParentNode().orElse(null) instanceof FieldDeclaration field)
                    || !field.isStatic() || !field.isFinal()) {
                return;
            }
            for (Subscription add : adds) {
                if (!(add.call().findAncestor(TypeDeclaration.class).orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                        || BeanScopes.isSingletonBean(owner) || Annotations.hasAny(owner, Set.of("Singleton"))
                        || !new StrongReferences(scan.classes(), owner, null, add.call()).retains(add.listener())) {
                    continue;
                }
                List<Subscription> matches = removals.getOrDefault(publisher, List.of());
                if (matches.stream().filter(add::sameEvent).noneMatch(remove -> sameCallback(add, remove)
                        || freshCallback(add, remove))) {
                    scan.report(add.call(), "Статический источник событий сохраняет ссылку на экземпляр "
                            + owner.getNameAsString() + ". Проверьте отписку при завершении его жизненного цикла");
                }
            }
        });
    }

    private static boolean sameCallback(Subscription add, Subscription remove) {
        Node first = ReferenceOrigins.identity(add.listener());
        return first != null && first == ReferenceOrigins.identity(remove.listener());
    }

    private static boolean freshCallback(Subscription add, Subscription remove) {
        if (sameCallback(add, remove)) {
            return false;
        }
        Expression first = ReferenceOrigins.source(add.listener());
        Expression second = ReferenceOrigins.source(remove.listener());
        if (first == second || first.findAncestor(TypeDeclaration.class).orElse(null)
                != second.findAncestor(TypeDeclaration.class).orElse(null)) {
            return false;
        }
        if (first instanceof MethodReferenceExpr left && second instanceof MethodReferenceExpr right) {
            Node receiver = ReferenceOrigins.identity(left.getScope());
            return receiver != null && receiver == ReferenceOrigins.identity(right.getScope())
                    && left.getIdentifier().equals(right.getIdentifier());
        }
        if (first instanceof LambdaExpr left && second instanceof LambdaExpr right) {
            if (Nodes.text(left).equals(Nodes.text(right))) {
                return true;
            }
        }
        return forwarding(first).filter(method -> forwarding(second).filter(method::equals).isPresent()).isPresent();
    }

    private static Optional<String> forwarding(Expression expression) {
        if (expression instanceof MethodReferenceExpr reference && reference.getScope().isThisExpr()) {
            return Optional.of(reference.getIdentifier());
        }
        if (!(expression instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1) {
            return Optional.empty();
        }
        Statement body = lambda.getBody();
        if (body.isBlockStmt() && body.asBlockStmt().getStatements().size() == 1) {
            body = body.asBlockStmt().getStatement(0);
        }
        if (body.isExpressionStmt() && body.asExpressionStmt().getExpression() instanceof MethodCallExpr call
                && call.getScope().filter(scope -> !scope.isThisExpr()).isEmpty()
                && call.getArguments().size() == 1
                && ReferenceOrigins.declaration(call.getArgument(0)) == lambda.getParameter(0)) {
            return Optional.of(call.getNameAsString());
        }
        return Optional.empty();
    }

    private static Map<Node, List<Subscription>> index(Review scan, boolean add) {
        Map<Node, List<Subscription>> result = new IdentityHashMap<>();
        String method = add ? "add" : "remove";
        scan.calls(method + "PropertyChangeListener", method + "VetoableChangeListener").forEach(call -> {
            int args = call.getArguments().size();
            if ((args != 1 && args != 2) || call.getScope().isEmpty()) {
                return;
            }
            Expression scope = call.getScope().get();
            Node publisher = ReferenceOrigins.identity(scope);
            if (publisher != null && (call.getNameAsString().endsWith("VetoableChangeListener")
                    ? LibraryTypes.isType(scope, VETO)
                    : LibraryTypes.isType(scope, PROPERTY) || LibraryTypes.isType(scope, SWING))) {
                result.computeIfAbsent(publisher, ignored -> new ArrayList<>())
                        .add(new Subscription(call, publisher, call.getArgument(args - 1)));
            }
        });
        return result;
    }
}
