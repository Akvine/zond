package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Review;

import java.util.Set;

/** WeakHashMap и Cleaner держат сильные ссылки на значение и действие очистки соответственно. */
public final class WeakOwners {
    private static final String WEAK_MAP = "java.util.WeakHashMap";
    private static final String CLEANER = "java.lang.ref.Cleaner";
    private static final Set<String> COMPUTE = Set.of("compute", "computeIfAbsent", "computeIfPresent");

    private WeakOwners() {
    }

    public static void weakMaps(Review scan) {
        scan.calls("put", "putIfAbsent", "compute", "computeIfAbsent", "computeIfPresent", "merge")
                .filter(call -> call.getArguments().size() == (call.getNameAsString().equals("merge") ? 3 : 2))
                .filter(call -> call.getScope().filter(WeakOwners::weakMap).isPresent())
                .forEach(call -> checkValue(scan, call));
    }

    private static boolean weakMap(Expression receiver) {
        if (LibraryTypes.declared(receiver).filter(type -> LibraryTypes.isType(type, WEAK_MAP)).isPresent()) {
            return true;
        }
        Expression source = ReferenceOrigins.source(receiver);
        if (source instanceof MethodCallExpr wrapper && wrapper.getArguments().size() == 1
                && wrapper.getNameAsString().equals("synchronizedMap")
                && LibrarySymbols.qualified(wrapper, "java.util.Collections")) {
            source = ReferenceOrigins.source(wrapper.getArgument(0));
        }
        return source instanceof ObjectCreationExpr map && map.getAnonymousClassBody().isEmpty()
                && LibraryTypes.isType(map.getType(), WEAK_MAP);
    }

    private static void checkValue(Review scan, MethodCallExpr call) {
        Node key = target(call.getArgument(0));
        if (key == null) {
            return;
        }
        Expression value = call.getArgument(1);
        Parameter computedKey = null;
        if (COMPUTE.contains(call.getNameAsString())) {
            if (!(ReferenceOrigins.source(value) instanceof LambdaExpr lambda) || lambda.getParameters().isEmpty()) {
                return;
            }
            computedKey = lambda.getParameter(0);
            value = lambda.getExpressionBody().orElse(null);
            if (value == null && lambda.getBody().isBlockStmt()
                    && lambda.getBody().asBlockStmt().getStatements().size() == 1
                    && lambda.getBody().asBlockStmt().getStatement(0) instanceof ReturnStmt result) {
                value = result.getExpression().orElse(null);
            }
        }
        if (value != null && new StrongReferences(scan.classes(), key, computedKey, call).retains(value)) {
            scan.report(call, "Значение WeakHashMap удерживает объект ключа. Пока запись существует, сборщик "
                    + "мусора не сможет очистить слабую ссылку. Храните независимое значение или WeakReference");
        }
    }

    private static Node target(Expression expression) {
        Node key = ReferenceOrigins.identity(expression);
        if (key instanceof Parameter parameter && !parameter.getType().isPrimitiveType()) {
            return key;
        }
        if (key instanceof TypeDeclaration<?>) {
            return key;
        }
        if (!(key instanceof VariableDeclarator variable) || variable.getType().isPrimitiveType()
                || variable.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isStatic()) {
            return null;
        }
        Expression source = ReferenceOrigins.source(expression);
        return source.isLiteralExpr() || source.isClassExpr() ? null : key;
    }

    public static void cleaners(Review scan) {
        scan.calls("register").filter(call -> call.getArguments().size() == 2)
                .filter(call -> call.getScope().filter(WeakOwners::cleaner).isPresent())
                .forEach(call -> {
                    Node owner = target(call.getArgument(0));
                    if (owner != null && new StrongReferences(scan.classes(), owner, null, call).retains(call.getArgument(1))) {
                        scan.report(call, "Действие Cleaner удерживает регистрируемый объект. Вынесите нужные "
                                + "для очистки данные в независимое состояние без ссылки на владельца");
                    }
                });
    }

    private static boolean cleaner(Expression receiver) {
        return LibraryTypes.declared(receiver).filter(type -> LibraryTypes.isType(type, CLEANER)).isPresent()
                || receiver instanceof MethodCallExpr factory && factory.getNameAsString().equals("create")
                && LibrarySymbols.qualified(factory, CLEANER);
    }
}
