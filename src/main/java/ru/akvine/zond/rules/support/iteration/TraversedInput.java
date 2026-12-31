package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TraversalSource;

import java.util.Set;

/** Промежуточный sorted() завершает чтение исходного списка до передачи значений следующей стадии. */
public record TraversedInput(IterationView view) {
    private static final Set<String> REFERENCES = Set.of("remove", "add", "addFirst", "addLast", "removeAll",
            "addAll", "retainAll", "offer", "offerFirst", "offerLast", "push");

    public static boolean structural(MethodReferenceExpr expression) {
        return REFERENCES.contains(expression.getIdentifier());
    }

    public static TraversedInput of(Expression iterable) {
        IterationView view = IterationView.of(ListStorage.iterationSource(iterable));
        return view.concurrent() || view.kind() == IterationView.Kind.FIXED ? null : new TraversedInput(view);
    }

    public static Expression collection(MethodCallExpr operation) {
        Expression current = operation.getScope().map(Nodes::unwrap).orElse(null);
        for (int step = 0; current != null && step < 32; step++) {
            Expression source = LocalTypes.initialExpression(current);
            if (!(source instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
                break;
            }
            if (Evidence.named(call, "stream", "parallelStream") && call.getArguments().isEmpty()) {
                return Nodes.unwrap(call.getScope().get());
            }
            if (call.getNameAsString().equals("sorted")) {
                return null;
            }
            if (!TraversalSource.stage(call.getNameAsString())) {
                break;
            }
            current = Nodes.unwrap(call.getScope().get());
        }
        return Evidence.named(operation, "forEach", "removeIf", "replaceAll") ? current : null;
    }

    public boolean same(ListMutation change) {
        return view.same(IterationView.of(ListStorage.iterationSource(change.receiver())));
    }

    public boolean same(MethodReferenceExpr reference) {
        Expression receiver = Nodes.unwrap(reference.getScope());
        if (!receiver.isTypeExpr()) {
            return view.same(IterationView.of(ListStorage.iterationSource(receiver)));
        }
        String name = MethodReferences.receiverName(reference);
        Node declaration = name.isEmpty() ? null : LocalTypes.findDeclaration(reference, name).orElse(null);
        if (declaration == view.root()) {
            return true;
        }
        return declaration instanceof VariableDeclarator local && !ConstantValues.isReassigned(local)
                && local.getInitializer().map(ListStorage::iterationSource).map(IterationView::of)
                .filter(view::same).isPresent();
    }
}
