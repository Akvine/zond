package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithArguments;
import com.github.javaparser.ast.stmt.ForEachStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractFlowRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.flow.VarargsFactory;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class NullVarargsArrayRule extends AbstractFlowRule {
    @Override
    public Set<FlowAnalysis.Kind> kinds() {
        return Set.of(FlowAnalysis.Kind.NULL_VARARGS_ARRAY);
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles, Set<FlowAnalysis.Kind> requested) {
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sourceFiles) {
            violations.addAll(projectCalls(source));
        }
        violations.addAll(super.checkProject(sourceFiles, requested));
        return violations;
    }

    public List<Violation> projectCalls(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (NullLiteralExpr literal : sourceFile.nodesOf(NullLiteralExpr.class)) {
            Node target = outer(literal).getParentNode().orElse(null);
            if (lastArgument(target, literal) && requiresArray(target, true)
                    && !CodeContexts.handlesRuntimeFailure(target, "NullPointerException")) {
                violations.add(violation(sourceFile, literal, "Литерал null передаётся как весь массив varargs."
                        + " Обращение к массиву может вызвать NullPointerException. Передайте пустой массив"
                        + " или явно укажите тип элемента, если нужен один элемент null"));
            }
        }
        return violations;
    }

    // Вызов f((T) null) передаёт ровно один элемент, а f((T[]) null) явно выражает намерение.
    public Expression outer(Expression value) {
        Expression current = value;
        while (current.getParentNode().orElse(null) instanceof EnclosedExpr parentheses) {
            current = parentheses;
        }
        return current;
    }

    public boolean lastArgument(Node target, Expression argument) {
        return target instanceof NodeWithArguments<?> call && !call.getArguments().isEmpty()
                && Nodes.unwrap(call.getArgument(call.getArguments().size() - 1)) == argument;
    }

    public boolean requiresArray(Node target, boolean followDelegate) {
        if (target instanceof MethodCallExpr call) {
            if (VarargsFactory.of(call) != VarargsFactory.NONE) {
                // Прямые вызовы JDK проверяет потоковый анализ с учётом статического типа массива.
                return !followDelegate;
            }
            return method(call).filter(declaration -> readsArray(declaration, call.getArguments().size(), followDelegate))
                    .isPresent();
        }
        if (target instanceof ObjectCreationExpr creation) {
            int count = creation.getArguments().size();
            return constructor(creation, count).filter(declaration -> readsArray(declaration, count, followDelegate))
                    .isPresent();
        }
        return false;
    }

    public Optional<MethodDeclaration> method(MethodCallExpr call) {
        Optional<MethodDeclaration> resolved = Types.declaration(call);
        if (resolved.isPresent() || Types.isLibraryCall(call)) {
            return resolved;
        }
        if (!(call.findAncestor(TypeDeclaration.class).orElse(null) instanceof TypeDeclaration<?> owner)
                || call.getScope().filter(scope -> !scope.isThisExpr()
                && !MethodCalls.isType(scope, owner.getNameAsString())).isPresent()) {
            return Optional.empty();
        }
        return MethodCalls.findCallee(call, owner);
    }

    public Optional<ConstructorDeclaration> constructor(ObjectCreationExpr creation, int count) {
        String name = creation.getType().getNameWithScope();
        Optional<TypeDeclaration<?>> owner = Types.projectType(creation)
                .or(() -> ProjectDeclarations.of(creation).find(name, creation));
        if (owner.isEmpty()) {
            return Optional.empty();
        }
        List<ConstructorDeclaration> matching = owner.get().getConstructors().stream()
                .filter(constructor -> constructor.getParameters().size() == count).toList();
        return matching.size() == 1 ? Optional.of(matching.getFirst()) : Optional.empty();
    }

    public boolean readsArray(CallableDeclaration<?> declaration, int count, boolean followDelegate) {
        // При другом числе аргументов null является одним из элементов или фиксированным аргументом.
        if (count == 0 || count != declaration.getParameters().size()) {
            return false;
        }
        Parameter tail = declaration.getParameter(count - 1);
        if (!tail.isVarArgs() || tail.isAnnotationPresent("Nullable") || ConstantValues.isReassigned(tail)) {
            return false;
        }
        return declaration.findFirst(NameExpr.class, name -> name.getNameAsString().equals(tail.getNameAsString())
                && LocalTypes.findDeclaration(name).orElse(null) == tail
                && dereferences(name, followDelegate)
                && !Guards.isGuarded(name, test -> Guards.isNullCheck(test, name.getNameAsString()))).isPresent();
    }

    public boolean dereferences(NameExpr name, boolean followDelegate) {
        Expression value = outer(name);
        Node parent = value.getParentNode().orElse(null);
        if (parent instanceof FieldAccessExpr field && field.getScope() == value
                || parent instanceof ArrayAccessExpr access && access.getName() == value
                || parent instanceof ForEachStmt loop && loop.getIterable() == value
                || parent instanceof MethodCallExpr call && call.getScope().orElse(null) == value) {
            return true;
        }
        // Фабрики часто передают массив конструктору или другому методу. Ограничиваем поиск одним переходом.
        return followDelegate && lastArgument(parent, name) && requiresArray(parent, false);
    }

    @Override
    public String code() {
        return RuleCodes.NULL_VARARGS_ARRAY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет вызовы с null на месте массива varargs, который затем используется без проверки";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
