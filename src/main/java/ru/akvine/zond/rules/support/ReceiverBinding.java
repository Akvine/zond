package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.List;

/** Точный класс получателя для выбранной компилятором сигнатуры. Неизвестный класс оставляет все реализации. */
public final class ReceiverBinding {
    private static final int LIMIT = 12;

    private ReceiverBinding() {
    }

    public static MethodDeclaration implementation(Expression scope, MethodDeclaration contract,
                                                    ProjectClasses classes) {
        if (scope == null || scope.isSuperExpr() || scope.isThisExpr() || contract.isStatic() || contract.isPrivate()
                || contract.isFinal() || !(contract.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || classes.hierarchy().children(owner).isEmpty()) {
            return null;
        }
        return select(resolve(scope, classes), contract);
    }

    public static MethodDeclaration select(TypeDeclaration<?> actual, MethodDeclaration contract) {
        if (actual == null || !(contract.getParentNode().orElse(null) instanceof TypeDeclaration<?> declared)
                || actual != declared && ProjectDeclarations.of(actual).ancestors(actual).stream()
                .noneMatch(parent -> parent == declared)) {
            return null;
        }
        MethodDeclaration chosen = null;
        for (MethodDeclaration candidate : VisibleMethods.of(actual, contract.getNameAsString())) {
            if (candidate.getBody().isEmpty() || !MethodSignatures.overridesIn(candidate, contract, actual)) {
                continue;
            }
            if (chosen != null) {
                return null;
            }
            chosen = candidate;
        }
        return chosen;
    }

    public record Selection(CallChains.Step caller, MethodCallExpr site, List<MethodDeclaration> allowed) {
        public boolean permits(MethodDeclaration target) {
            if (allowed == null) {
                return true;
            }
            for (MethodDeclaration candidate : allowed) {
                if (candidate == target) {
                    return true;
                }
            }
            return false;
        }
    }

    public static Selection select(CallGraph graph, Node entry, CallChains.Step step, MethodCallExpr site) {
        MethodDeclaration contract = graph.declarationOf(site).orElse(null);
        ReceiverOrigin source = ReceiverOrigin.of(entry, step, site);
        if (contract == null || contract.isStatic() || source == null) {
            return new Selection(step, site, null);
        }
        ReceiverOrigin input = ConstructedReceiver.argument(graph, entry, source);
        List<MethodDeclaration> allowed = (input == null ? source : input).targets(graph, entry, contract);
        return new Selection(step, site, allowed);
    }

    public static TypeDeclaration<?> resolve(Expression expression, ProjectClasses classes) {
        return resolve(expression, null, null, classes, LIMIT);
    }

    public static TypeDeclaration<?> resolve(Expression expression, Node entry, CallChains.Step step,
                                              ProjectClasses classes, int budget) {
        if (budget <= 0) {
            return null;
        }
        Expression scope = Nodes.unwrap(expression);
        if (scope instanceof ObjectCreationExpr object && object.getAnonymousClassBody().isEmpty()) {
            return classes.resolveType(object.getType()).orElse(null);
        }
        if (scope instanceof CastExpr cast) {
            return resolve(cast.getExpression(), entry, step, classes, budget - 1);
        }
        if (scope instanceof ConditionalExpr choice) {
            Boolean condition = ConstantValues.condition(choice.getCondition()).orElse(null);
            if (condition != null) {
                return resolve(condition ? choice.getThenExpr() : choice.getElseExpr(), entry, step, classes, budget - 1);
            }
            TypeDeclaration<?> left = resolve(choice.getThenExpr(), entry, step, classes, budget / 2);
            return left != null && left == resolve(choice.getElseExpr(), entry, step, classes, budget / 2) ? left : null;
        }
        if (scope instanceof MethodCallExpr factory) {
            return product(factory, entry, step, classes, budget);
        }
        Node declared;
        if (scope.isTypeExpr() && scope.getParentNode().orElse(null) instanceof MethodReferenceExpr reference) {
            declared = LocalTypes.findDeclaration(reference, MethodReferences.receiverName(reference)).orElse(null);
        } else if (scope.isNameExpr() || scope.isFieldAccessExpr() && scope.asFieldAccessExpr().getScope().isThisExpr()) {
            declared = LocalTypes.findDeclaration(scope).orElse(null);
        } else {
            return null;
        }
        if (declared instanceof VariableDeclarator local && local.getInitializer().isPresent()
                && (local.getParentNode().orElse(null) instanceof FieldDeclaration field
                ? field.isFinal() : !ConstantValues.isReassigned(local))) {
            return resolve(local.getInitializer().orElseThrow(), entry, step, classes, budget - 1);
        }
        if (step != null && declared instanceof Parameter parameter
                && parameter.getParentNode().orElse(null) == step.method() && !parameter.isVarArgs()
                && !ConstantValues.isReassigned(parameter)
                && (step.incoming() == null ? entry : step.incoming()) instanceof MethodCallExpr call) {
            int position = step.method().getParameters().indexOf(parameter);
            if (position >= 0 && position < call.getArguments().size()) {
                return resolve(call.getArgument(position), entry, step.previous(), classes, budget - 1);
            }
        }
        return null;
    }

    /** Подставляем только однозначную фабрику без виртуального переопределения. */
    public static TypeDeclaration<?> product(MethodCallExpr factory, Node entry, CallChains.Step step,
                                              ProjectClasses classes, int budget) {
        MethodDeclaration method = CallFrame.declared(factory);
        if (method == null || !CallFrame.fixed(method) || method.getParameters().size() != factory.getArguments().size()
                || method.getBody().isEmpty()) {
            return null;
        }
        List<ReturnStmt> results = method.getBody().orElseThrow().findAll(ReturnStmt.class, statement ->
                Nodes.enclosingCallable(statement).orElse(null) == method && !Nodes.isInNestedScope(statement, method));
        if (results.size() != 1 || results.getFirst().getExpression().isEmpty()) {
            return null;
        }
        Expression output = Nodes.unwrap(results.getFirst().getExpression().orElseThrow());
        if (output instanceof ConditionalExpr choice) {
            Boolean test = new ArgumentFacts().invoke(factory, method).condition(choice.getCondition()).orElse(null);
            if (test != null) {
                output = test ? choice.getThenExpr() : choice.getElseExpr();
            }
        }
        CallChains.Step nested = new CallChains.Step(method, step, 1, true, factory);
        return resolve(output, entry, nested, classes, budget - 1);
    }
}
