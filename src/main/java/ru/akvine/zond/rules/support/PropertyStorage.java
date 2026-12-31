package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Отличает общую коллекцию от разных наборов на каждом шаге и от известного малого аргумента конструктора. */
public final class PropertyStorage {
    private PropertyStorage() {
    }

    public static boolean repeated(CollectionProperty property, Node site, Node iteration) {
        Node owner = property.owner();
        if (!Loops.isDeclaredOutside(iteration, owner) || ConstantValues.isReassigned(owner)
                || LinearSources.isSmall(property.declaration())) {
            return false;
        }
        if (property.path().isEmpty()) {
            return true;
        }
        Expression source;
        List<Write> writes = new ArrayList<>();
        Node scope = Nodes.invocationOwner(site).orElse(iteration);
        for (int i = 0; i < property.path().size(); i++) {
            Node part = property.path().get(i);
            if (!(part.getParentNode().orElse(null) instanceof FieldDeclaration field) || field.isFinal()) {
                continue;
            }
            List<Node> prefix = property.path().subList(0, i);
            String member = CollectionProperty.name(part);
            for (MethodCallExpr call : scope.findAll(MethodCallExpr.class)) {
                if (!PropertyProjection.setter(call, member) || call.getScope().isEmpty()
                        || !receiver(property, prefix, call.getScope().get()) || !visible(call, site, iteration)) {
                    continue;
                }
                writes.add(new Write(call, call.getArgument(0), i + 1 == property.path().size()));
            }
            for (AssignExpr assign : scope.findAll(AssignExpr.class)) {
                if (assign.getTarget() instanceof FieldAccessExpr target && target.getNameAsString().equals(member)
                        && receiver(property, prefix, target.getScope()) && visible(assign, site, iteration)) {
                    writes.add(new Write(assign, assign.getValue(), i + 1 == property.path().size()));
                }
            }
        }
        if (writes.isEmpty()) {
            source = initial(property);
        } else {
            Write supplying = reaching(writes, site, iteration);
            if (supplying == null || !supplying.leaf()
                    || Nodes.isInside(supplying.site(), iteration) && !stable(supplying.value(), iteration)) {
                return false;
            }
            source = supplying.value();
        }
        return source == null || !IterationBounds.isSmallSource(source) && !GuardedSize.smallSource(source, site);
    }

    public record Write(Expression site, Expression value, boolean leaf) {
    }

    /** Последняя запись перед чтением важнее начального значения и записей в конце предыдущей итерации. */
    public static Write reaching(List<Write> writes, Node site, Node iteration) {
        if (writes.stream().anyMatch(write -> write.site().getEnd().isEmpty())) {
            return null;
        }
        writes.sort(Comparator.comparing(write -> write.site().getEnd().orElseThrow()));
        Write before = null;
        Write inside = null;
        Write previous = null;
        for (Write write : writes) {
            if (Evidence.before(write.site(), site)) {
                if (Nodes.isInside(write.site(), iteration)) {
                    inside = write;
                } else {
                    before = write;
                }
            } else if (Nodes.isInside(write.site(), iteration)) {
                previous = write;
            }
        }
        if (inside != null && !Branches.isConditionalBefore(inside.site(), site)) {
            return inside;
        }
        if (previous != null) {
            return previous;
        }
        return inside != null ? inside : before;
    }

    public static boolean visible(Expression write, Node site, Node loop) {
        return !ConstantValues.isUnreachable(write, null) && (Nodes.isInside(write, loop)
                || Evidence.before(write, site) && !Branches.areExclusive(write, site));
    }

    public static boolean stable(Expression value, Node loop) {
        if (value instanceof ConditionalExpr choice) {
            Boolean known = ConstantValues.condition(choice.getCondition()).orElse(null);
            if (known != null) {
                return stable(known ? choice.getThenExpr() : choice.getElseExpr(), loop);
            }
            return stable(choice.getThenExpr(), loop) || stable(choice.getElseExpr(), loop);
        }
        if (IterationBounds.isSmallSource(value)) {
            return false;
        }
        Node declared = LocalTypes.aliasRoot(value).orElse(null);
        return declared != null && Loops.isDeclaredOutside(loop, declared) && !ConstantValues.isReassigned(declared);
    }

    public static boolean receiver(CollectionProperty property, List<Node> prefix, Expression expression) {
        if (prefix.isEmpty()) {
            return LocalTypes.aliasRoot(expression).orElse(null) == property.owner();
        }
        CollectionProperty read = CollectionProperty.read(expression);
        if (read == null || read.owner() != property.owner() || prefix.size() != read.path().size()) {
            return false;
        }
        for (int i = 0; i < prefix.size(); i++) {
            if (read.path().get(i) != prefix.get(i)) {
                return false;
            }
        }
        return true;
    }

    public static Expression initial(CollectionProperty property) {
        if (!(property.owner() instanceof VariableDeclarator local)
                || !(local.getInitializer().orElse(null) instanceof ObjectCreationExpr creation)
                || creation.getAnonymousClassBody().isPresent()) {
            return null;
        }
        List<String> path = property.path().stream().map(CollectionProperty::name).toList();
        PropertyProjection.Component component = new PropertyProjection().component(creation, path);
        if (component != null && component.consumed() == path.size()) {
            return component.value();
        }
        return path.size() == 1 ? inherited(creation, path.getFirst()) : null;
    }

    public static Expression inherited(ObjectCreationExpr creation, String property) {
        ProjectDeclarations declarations = ProjectDeclarations.of(creation);
        TypeDeclaration<?> owner = declarations.find(creation.getType().getNameWithScope(), creation).orElse(null);
        if (owner == null || !owner.isClassOrInterfaceDeclaration()
                || owner.asClassOrInterfaceDeclaration().getExtendedTypes().size() != 1
                || DeclaredMembers.of(owner).field(property).isPresent()) {
            return null;
        }
        ConstructorDeclaration constructor = ConstructorSelection.choose(owner.getConstructors(),
                creation.getArguments()).orElse(null);
        if (constructor == null || constructor.getBody().getStatements().size() != 1) {
            return null;
        }
        Statement only = constructor.getBody().getStatement(0);
        if (!(only instanceof ExplicitConstructorInvocationStmt delegation) || delegation.isThis()) {
            return null;
        }
        String base = owner.asClassOrInterfaceDeclaration().getExtendedTypes().getFirst().orElseThrow().getNameWithScope();
        TypeDeclaration<?> parent = declarations.find(base, owner).orElse(null);
        if (parent == null) {
            return null;
        }
        Integer position = new ConstructorFields(new PersistenceAccessors())
                .bindings(parent, delegation.getArguments(), 0).map(values -> values.get(property)).orElse(null);
        if (position == null || position < 0 || position >= delegation.getArguments().size()
                || !(LocalTypes.findDeclaration(delegation.getArgument(position)).orElse(null) instanceof Parameter source)) {
            return null;
        }
        int index = constructor.getParameters().indexOf(source);
        return index >= 0 && index < creation.getArguments().size() ? creation.getArgument(index) : null;
    }
}
