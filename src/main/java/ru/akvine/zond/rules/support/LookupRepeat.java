package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.Statement;

import java.util.List;
import java.util.Optional;

/** Общие условия для прямого поиска и вызова вспомогательного метода в обработчике данных. */
public final class LookupRepeat {
    private LookupRepeat() {
    }

    public static boolean active(Node site) {
        return !TestClasses.isInside(site) && !ConstantValues.isUnreachable(site, null)
                && !LazyPipeline.insideDormantCallback(site);
    }

    public static Optional<Node> iteration(Node site, int targetJava) {
        if (!StreamDemand.mayRepeat(site, targetJava)) {
            return Optional.empty();
        }
        Expression function = CallbackLoops.enclosingFunction(site);
        if (function != null && CallbackLoops.special(function)) {
            return DataCallbacks.executions(function, targetJava).stream()
                    .filter(use -> repeats(use, targetJava))
                    .findFirst().map(use -> function);
        }
        Optional<Node> outer = Loops.enclosingIteration(site);
        if (outer.isEmpty() || Nodes.isInNestedScope(site, outer.get()) || IterationUse.small(site)
                || (site instanceof Statement statement ? Loops.exitsAfter(statement) : Loops.endsIteration(site))) {
            return Optional.empty();
        }
        return outer;
    }

    public static boolean repeats(DataTraversal use, int targetJava) {
        MethodCallExpr call = use.operation();
        if (DataCallbacks.applied(call, use.input())) {
            return !IterationUse.small(call) && Loops.enclosingIteration(call)
                    .filter(loop -> !IterationBounds.isSmallIteration(loop)).isPresent();
        }
        StreamDemand demand = StreamDemand.at(call, targetJava);
        return !use.small() && !demand.skipped() && demand.reason() != StreamDemand.Reason.FIRST_ELEMENT;
    }

    public static boolean repeated(Node site, Node iteration, Optional<Expression> source, List<Expression> keys) {
        if (source.isPresent() && !shared(source.get(), site, iteration)) {
            return false;
        }
        return !CodeContexts.isRetryLoop(iteration) && !CodeContexts.isChainWalk(iteration)
                && keys.stream().anyMatch(key -> KeyLookups.varyingKey(iteration, key));
    }

    public static boolean shared(Expression source, Node site, Node iteration) {
        if (GuardedSize.smallSource(source, site)) {
            return false;
        }
        CollectionProperty property = CollectionProperty.read(source);
        if (property != null) {
            return PropertyStorage.repeated(property, site, iteration);
        }
        return declarationOf(source).filter(owner -> Loops.isDeclaredOutside(iteration, owner)).isPresent();
    }

    public static boolean sharedAtCaller(Expression collection, Optional<Expression> argument, Node site, Node iteration) {
        if (argument.isEmpty()) {
            return true;
        }
        CollectionProperty property = CollectionProperty.read(collection);
        if (property == null || property.path().isEmpty()) {
            return true;
        }
        return LocalTypes.aliasRoot(argument.get())
                .map(holder -> PropertyStorage.repeated(property.on(holder), site, iteration)).orElse(false);
    }

    public static Optional<Node> declarationOf(Expression source) {
        CollectionProperty property = CollectionProperty.read(source);
        if (property != null) {
            return Optional.of(property.owner()).filter(KeyLookups::stableCollection);
        }
        Expression base = Nodes.unwrap(source);
        while (true) {
            if (LinearSources.mapView(base)) {
                base = Nodes.unwrap(base.asMethodCallExpr().getScope().orElseThrow());
            }
            Optional<Expression> alias = LocalTypes.stableLocal(base).flatMap(VariableDeclarator::getInitializer)
                    .map(Nodes::unwrap).filter(value -> value.isNameExpr() || value.isFieldAccessExpr()
                            || LinearSources.mapView(value));
            if (alias.isEmpty() || alias.get().getBegin().isEmpty() || base.getBegin().isEmpty()
                    || !alias.get().getBegin().get().isBefore(base.getBegin().get())) {
                break;
            }
            base = alias.get();
        }
        return LocalTypes.findDeclaration(base).filter(KeyLookups::stableCollection);
    }
}
