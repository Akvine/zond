package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import ru.akvine.zond.rules.support.CallChains.Step;

/** Связывает поле со входом конструктора только пока есть гарантия, что объект не передан на изменение. */
public final class ConstructedReceiver {
    private ConstructedReceiver() {
    }

    public static ReceiverOrigin argument(CallGraph graph, Node entry, ReceiverOrigin field) {
        Step caller = field.caller();
        if (caller == null || !(LocalTypes.findDeclaration(field.value()).orElse(null) instanceof VariableDeclarator member)
                || !(member.getParentNode().orElse(null) instanceof FieldDeclaration declaration)
                || declaration.isStatic() || !declaration.isPrivate() && !declaration.isFinal()
                || !(declaration.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || !((caller.incoming() == null ? entry : caller.incoming()) instanceof MethodCallExpr call)) {
            return null;
        }
        ReceiverOrigin wrapper = ReceiverOrigin.of(entry, caller.previous(), call);
        if (wrapper == null || !(LocalTypes.initialExpression(wrapper.value()) instanceof ObjectCreationExpr object)
                || object.getAnonymousClassBody().isPresent() || object.getArguments().isEmpty()
                || graph.classes().resolveType(object.getType()).orElse(null) != owner) {
            return null;
        }
        if (!declaration.isFinal() && (!isolated(graph, object, wrapper.value(), member, field)
                || !unchanged(field, wrapper, member))) {
            return null;
        }
        ConstructorFields constructors = new ConstructorFields(new PersistenceAccessors());
        Integer index = constructors.of(object, owner).get(member.getNameAsString());
        if (index == null || index < 0 || index >= object.getArguments().size()) {
            return null;
        }
        return new ReceiverOrigin(Nodes.unwrap(object.getArgument(index)), wrapper.caller());
    }

    public static boolean isolated(CallGraph graph, ObjectCreationExpr creation, Expression receiver,
                                   VariableDeclarator member, ReceiverOrigin field) {
        if (creation == receiver) {
            return true;
        }
        VariableDeclarator local = LocalTypes.stableLocal(receiver).orElse(null);
        if (local == null || local.getInitializer().map(Nodes::unwrap).orElse(null) != creation) {
            return false;
        }
        Node scope = Nodes.localBindingScope(local).orElse(null);
        return scope != null && scope.findFirst(NameExpr.class, usage -> usage != receiver
                && usage.getNameAsString().equals(local.getNameAsString())
                && LocalTypes.findDeclaration(usage).orElse(null) == local
                && !unrelatedSetting(graph, usage, member)
                && !deferredUntilAfterRead(graph, receiver, usage, field)).isEmpty();
    }

    /** Замыкание в аргументе может менять поле, но только после того, как его действительно вызвали. */
    public static boolean deferredUntilAfterRead(CallGraph graph, Expression receiver, NameExpr capture,
                                                 ReceiverOrigin field) {
        if (!(receiver.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || Nodes.enclosingLoop(call).isPresent() || !Nodes.isInside(capture, call)) {
            return false;
        }
        MethodDeclaration method = field.caller().method();
        if (!method.getNameAsString().equals(call.getNameAsString())
                || call.getArguments().size() != method.getParameters().size()
                || !Nodes.isInside(field.value(), method)) {
            return false;
        }
        for (int i = 0; i < call.getArguments().size(); i++) {
            Expression argument = Nodes.unwrap(call.getArgument(i));
            if (!Nodes.isInside(capture, argument)) {
                continue;
            }
            if (!argument.isLambdaExpr() && !passiveCallback(graph, argument, capture)) {
                return false;
            }
            Parameter task = method.getParameter(i);
            return method.findFirst(NameExpr.class, name -> name.getNameAsString().equals(task.getNameAsString())
                    && LocalTypes.findDeclaration(name).orElse(null) == task && relevant(name, field.value())).isEmpty();
        }
        return false;
    }

    /** У анонимного объекта конструктор и инициализаторы выполняются сразу. */
    public static boolean passiveCallback(CallGraph graph, Expression argument, NameExpr capture) {
        if (!(argument instanceof ObjectCreationExpr object) || object.getAnonymousClassBody().isEmpty()
                || !object.getArguments().isEmpty() || object.getAnonymousClassBody().get().stream()
                .anyMatch(member -> !member.isMethodDeclaration())
                || !(graph.classes().resolveType(object.getType()).orElse(null) instanceof ClassOrInterfaceDeclaration type)) {
            return false;
        }
        if (!type.isInterface() && (!type.getExtendedTypes().isEmpty() || !type.getConstructors().isEmpty()
                || type.getMembers().stream().anyMatch(member -> member.isInitializerDeclaration()
                || member.isFieldDeclaration() && !member.asFieldDeclaration().isStatic()))) {
            return false;
        }
        return object.getAnonymousClassBody().get().stream().anyMatch(member -> Nodes.isInside(capture, member));
    }

    /** Отдельная настройка другой опции допустима, если её тело известно и не передаёт объект дальше. */
    public static boolean unrelatedSetting(CallGraph graph, NameExpr use, VariableDeclarator member) {
        if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || call.getScope().orElse(null) != use || call.getArguments().size() != 1
                || !call.getNameAsString().startsWith("set") || graph.targetsOf(call).size() != 1) {
            return false;
        }
        MethodDeclaration setting = graph.targetsOf(call).getFirst();
        return setting.getType().isVoidType() && setting.getBody().isPresent()
                && preservesField(setting, null, member);
    }

    public static boolean unchanged(ReceiverOrigin field, ReceiverOrigin wrapper, VariableDeclarator member) {
        Node use = field.value();
        for (Step step = field.caller(); step != wrapper.caller(); step = step.previous()) {
            if (step == null || !preservesField(step.method(), use, member)) {
                return false;
            }
            use = step.incoming();
        }
        return true;
    }

    public static boolean preservesField(MethodDeclaration method, Node use, VariableDeclarator field) {
        if (method.findFirst(AssignExpr.class, write -> relevant(write, use)
                && PersistenceAccessors.field(write.getTarget())
                .filter(field.getNameAsString()::equals).isPresent()).isPresent()) {
            return false;
        }
        for (ThisExpr self : method.findAll(ThisExpr.class)) {
            Node parent = self.getParentNode().orElse(null);
            if (parent != use && !(parent instanceof FieldAccessExpr)
                    && relevant(self, use)) {
                return false;
            }
        }
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (call != use && relevant(call, use) && (call.getScope().isEmpty()
                    || call.getScope().get().isThisExpr() || call.getScope().get().isSuperExpr())) {
                return false;
            }
        }
        return true;
    }

    public static boolean relevant(Node candidate, Node use) {
        return use == null || Nodes.enclosingLoop(use).isPresent()
                || !Branches.areExclusive(candidate, use) && !Evidence.before(use, candidate);
    }
}
