package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Общее объявление get() допускает null. Результат конкретного Supplier зависит от его источника. */
public final class SupplierResults {
    private static final String SPRING = "org.springframework.util.function.SingletonSupplier";
    private static final String SUPPLIER = "java.util.function.Supplier";
    private static final int LIMIT = 8;
    private final SourceNullness contracts;
    private final ProjectClasses classes;
    private final Map<MethodCallExpr, FlowValue> results = new IdentityHashMap<>();

    public SupplierResults(List<SourceFile> sources, ProjectClasses classes) {
        this.contracts = new SourceNullness(sources);
        this.classes = classes;
    }

    public FlowValue result(MethodCallExpr call) {
        if (!results.containsKey(call)) {
            FlowValue value = call.getScope().map(scope -> supplier(scope, LIMIT)).orElse(null);
            results.put(call, value);
        }
        return results.get(call);
    }

    private FlowValue supplier(Expression input, int depth) {
        if (depth <= 0) {
            return null;
        }
        Expression value = Nodes.unwrap(input);
        if (value instanceof CastExpr cast) {
            return compatible(cast.getType()) ? supplier(cast.getExpression(), depth - 1) : null;
        }
        if (value instanceof MethodReferenceExpr reference) {
            if (reference.getIdentifier().equals("new")) {
                return present(reference);
            }
            List<MethodDeclaration> targets = MethodReferences.targets(reference, classes);
            return targets.size() == 1 ? returned(targets.getFirst()) : null;
        }
        if (value instanceof LambdaExpr lambda && lambda.getParameters().isEmpty()) {
            if (lambda.getExpressionBody().isPresent()) {
                return expression(lambda.getExpressionBody().orElseThrow(), depth - 1);
            }
            if (lambda.getBody().isBlockStmt() && lambda.getBody().asBlockStmt().getStatements().size() == 1
                    && lambda.getBody().asBlockStmt().getStatement(0) instanceof ReturnStmt result) {
                return result.getExpression().map(expr -> expression(expr, depth - 1)).orElse(null);
            }
            return null;
        }
        if (value instanceof MethodCallExpr factory && singleton(factory)) {
            Expression argument = Nodes.unwrap(factory.getArgument(0));
            if (argument.isStringLiteralExpr()) {
                return present(argument);
            }
            return supplier(argument, depth - 1);
        }
        if (!value.isNameExpr() && !(value.isFieldAccessExpr()
                && value.asFieldAccessExpr().getScope().isThisExpr())) {
            return null;
        }
        if (!(LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator local)
                || local.getInitializer().isEmpty() || !compatible(local.getType())) {
            return null;
        }
        if (local.getParentNode().orElse(null) instanceof FieldDeclaration field
                ? !field.isFinal() : ConstantValues.isReassigned(local)) {
            return null;
        }
        return supplier(local.getInitializer().orElseThrow(), depth - 1);
    }

    private static boolean compatible(Type type) {
        if (LibraryTypes.isType(type, SUPPLIER) || LibraryTypes.isType(type, SPRING)) {
            return true;
        }
        return type.isClassOrInterfaceType() && type.asClassOrInterfaceType().getNameAsString().equals("SingletonSupplier")
                && ProjectDeclarations.of(type).find(type.asClassOrInterfaceType().getNameWithScope(), type)
                .flatMap(TypeDeclaration::getFullyQualifiedName).filter(SPRING::equals).isPresent();
    }

    private static boolean singleton(MethodCallExpr factory) {
        if (!factory.getNameAsString().equals("of") || factory.getArguments().size() != 1) {
            return false;
        }
        if (LibrarySymbols.qualified(factory, SPRING)) {
            return true;
        }
        MethodDeclaration method = CallFrame.declared(factory);
        if (method != null) {
            return method.isStatic() && method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                    && owner.getFullyQualifiedName().filter(SPRING::equals).isPresent();
        }
        // Тело библиотеки есть в проекте, но перегрузка могла не разрешиться из-за ссылки на метод.
        Expression scope = factory.getScope().orElse(null);
        return scope != null && scope.isNameExpr() && LocalTypes.findDeclaration(scope).isEmpty()
                && ProjectDeclarations.of(scope).find(scope.asNameExpr().getNameAsString(), scope)
                .flatMap(TypeDeclaration::getFullyQualifiedName).filter(SPRING::equals).isPresent();
    }

    private FlowValue expression(Expression input, int depth) {
        if (depth <= 0) {
            return null;
        }
        Expression value = Nodes.unwrap(input);
        if (value.isNullLiteralExpr()) {
            return FlowValue.nullValue("функция Supplier возвращает null", value);
        }
        if (value.isLiteralExpr() || value.isObjectCreationExpr() || value.isArrayCreationExpr()
                || value.isThisExpr() || value.isClassExpr()) {
            return present(value);
        }
        if (value instanceof MethodCallExpr call) {
            return returned(CallFrame.declared(call));
        }
        if (value instanceof ConditionalExpr choice) {
            Boolean known = new ArgumentFacts().condition(choice.getCondition()).orElse(null);
            if (known != null) {
                return expression(known ? choice.getThenExpr() : choice.getElseExpr(), depth - 1);
            }
            FlowValue left = expression(choice.getThenExpr(), depth / 2);
            FlowValue right = expression(choice.getElseExpr(), depth / 2);
            if (left != null && right != null && left.isNotNull() && right.isNotNull()) {
                return present(value);
            }
            if (left != null && left.isNullish() || right != null && right.isNullish()) {
                return possible(value);
            }
        }
        return null;
    }

    private FlowValue returned(MethodDeclaration method) {
        if (method == null) {
            return null;
        }
        if (contracts.nullable(method)) {
            return possible(method);
        }
        // Явный возврат null важнее неявного контракта пакета.
        if (method.findFirst(ReturnStmt.class, statement -> Nodes.enclosingCallable(statement).orElse(null) == method
                && !Nodes.isInNestedScope(statement, method) && statement.getExpression().filter(value ->
                containsNull(value, LIMIT)).isPresent() && !ConstantValues.isUnreachable(statement, method)).isPresent()) {
            return possible(method);
        }
        return contracts.required(method) ? present(method) : null;
    }

    private static boolean containsNull(Expression input, int depth) {
        Expression value = Nodes.unwrap(input);
        return value.isNullLiteralExpr() || depth > 0 && value instanceof ConditionalExpr branch
                && (containsNull(branch.getThenExpr(), depth - 1) || containsNull(branch.getElseExpr(), depth - 1));
    }

    private static FlowValue present(Node origin) {
        return FlowValue.notNull("функция Supplier создаёт непустую ссылку", origin);
    }

    private static FlowValue possible(Node origin) {
        return FlowValue.maybeNull("функция Supplier может вернуть null", origin);
    }
}
