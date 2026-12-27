package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.Optional;

/** Spring TestContext допускает непубличный метод, но вызывает его до создания экземпляра теста. */
public final class DynamicTestProperties {
    public enum Kind { STATIC, PARAMETER, KEY, SUPPLIER }

    private static final String CONTEXT = "org.springframework.test.context";
    private static final String REGISTRY = "DynamicPropertyRegistry";

    private DynamicTestProperties() {
    }

    public static void inspect(Review scan, Kind kind) {
        scan.methods().filter(DynamicTestProperties::dynamic).forEach(method -> {
            boolean correct = registryParameter(method);
            if (kind == Kind.STATIC && !method.isStatic()) {
                scan.report(method, "Сделайте метод static, чтобы Spring мог вызвать его при создании контекста.");
            } else if (kind == Kind.PARAMETER && !correct) {
                scan.report(method, "Оставьте ровно один параметр типа DynamicPropertyRegistry.");
            } else if (correct && method.isStatic() && (kind == Kind.KEY || kind == Kind.SUPPLIER)) {
                checkRegistry(scan, method, kind);
            }
        });
    }

    private static boolean dynamic(MethodDeclaration method) {
        return !method.getAnnotations().isEmpty() && Annotations.find(method, "DynamicPropertySource")
                .filter(annotation -> AnnotationOrigin.matches(annotation, CONTEXT)).isPresent();
    }

    private static boolean registryParameter(MethodDeclaration method) {
        if (method.getParameters().size() != 1 || method.getParameter(0).isVarArgs()
                || !method.getParameter(0).getType().isClassOrInterfaceType()) {
            return false;
        }
        String type = method.getParameter(0).getType().asClassOrInterfaceType().getNameWithScope();
        if (!type.equals(REGISTRY)) {
            return type.equals(CONTEXT + "." + REGISTRY);
        }
        return method.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .noneMatch(item -> !item.isAsterisk() && item.getName().getIdentifier().equals(REGISTRY)
                        && !item.getNameAsString().equals(CONTEXT + "." + REGISTRY));
    }

    private static void checkRegistry(Review scan, MethodDeclaration method, Kind kind) {
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("add") || call.getArguments().size() != 2
                    || call.getScope().isEmpty() || Nodes.isInNestedScope(call, method)
                    || ConstantValues.isUnreachable(call, method)) {
                continue;
            }
            Optional<Node> target = LocalTypes.aliasRoot(call.getScope().get());
            if (target.orElse(null) != method.getParameter(0)) {
                continue;
            }
            Expression key = Nodes.unwrap(call.getArgument(0));
            Expression supplier = Nodes.unwrap(call.getArgument(1));
            if (kind == Kind.KEY && (nullLiteral(key)
                    || ConstantValues.evaluate(key).filter(String.class::isInstance)
                    .map(String.class::cast).filter(String::isBlank).isPresent())) {
                scan.reportAt(key, "Имя в DynamicPropertyRegistry.add должно содержать непробельный символ.");
            }
            if (kind == Kind.SUPPLIER && nullLiteral(supplier)) {
                scan.reportAt(supplier, "Второй аргумент add должен содержать объект Supplier.");
            }
        }
    }

    private static boolean nullLiteral(Expression value) {
        Expression source = LocalTypes.initialExpression(value);
        return source.isNullLiteralExpr() || source.isCastExpr()
                && Nodes.unwrap(source.asCastExpr().getExpression()).isNullLiteralExpr();
    }
}
