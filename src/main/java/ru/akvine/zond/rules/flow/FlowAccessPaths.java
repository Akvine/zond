package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import java.util.Optional;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

/** Имена переменных, цепочек полей и элементов массива в состоянии метода. */
public final class FlowAccessPaths {
    private FlowAccessPaths() {}

    // Под таким именем в состоянии хранится поле своего объекта
    public static final String THIS = "this.";
    public static final String LENGTH = "length";

    /**
     * @return имя, под которым значение выражения хранится в состоянии: локальная переменная, параметр
     * либо поле своего объекта (field и this.field); null - выражение не отслеживается
     */
    public static String key(Expression expression, FlowState state) {
        Expression unwrapped = Nodes.unwrap(expression);
        if (unwrapped instanceof NameExpr name) {
            String local = name.getNameAsString();
            if (state.has(local)) {
                return local;
            }
            return state.has(THIS + local) ? THIS + local : null;
        }
        if (unwrapped instanceof FieldAccessExpr access
                && access.getScope().isThisExpr()
                && state.has(THIS + access.getNameAsString())) {
            return THIS + access.getNameAsString();
        }
        return null;
    }

    public static boolean isEnumConstant(Expression expression) {
        if (!(expression instanceof FieldAccessExpr access) || !(access.getScope() instanceof NameExpr name)
                || LocalTypes.findDeclaration(name).isPresent()) {
            return false;
        }
        return ProjectDeclarations.of(name).find(name.getNameAsString(), name).orElse(null)
                instanceof EnumDeclaration enumeration && !enumeration.isAncestorOf(access)
                && enumeration.getEntries().stream()
                        .anyMatch(entry -> entry.getNameAsString().equals(access.getNameAsString()));
    }

    private static MethodDeclaration localGetter(MethodCallExpr call) {
        TypeDeclaration<?> type = LocalTypes.typeOf(call.getScope().orElseThrow())
                .flatMap(name -> ProjectDeclarations.of(call).find(name, call))
                .orElse(null);
        if (type == null) {
            return null;
        }
        MethodDeclaration candidate = null;
        for (MethodDeclaration method : DeclaredMembers.of(type).methods(call.getNameAsString())) {
            if (!method.getParameters().isEmpty()) {
                continue;
            }
            if (candidate != null) {
                return null;
            }
            candidate = method;
        }
        return candidate;
    }

    /** Только непосредственное чтение поля. Вычисляемый геттер может возвращать новое значение при каждом вызове. */
    public static String returnedField(MethodDeclaration getter) {
        if (getter == null || getter.isStatic() || !getter.getParameters().isEmpty() || getter.getBody().isEmpty()) {
            return null;
        }
        BlockStmt body = getter.getBody().get();
        if (body.getStatements().size() != 1 || !(body.getStatement(0) instanceof ReturnStmt ret)) {
            return null;
        }
        Expression value = ret.getExpression().map(Nodes::unwrap).orElse(null);
        if (value instanceof NameExpr name) {
            return name.getNameAsString();
        }
        return value instanceof FieldAccessExpr access && access.getScope().isThisExpr() ? access.getNameAsString() : null;
    }

    public static String heapName(Expression expression, FlowState state) {
        Expression current = Nodes.unwrap(expression);
        String suffix = "";
        for (int depth = 0; depth <= 10; depth++) {
            String name = key(current, state);
            if (name != null) {
                return name + suffix;
            }
            if (current instanceof FieldAccessExpr access) {
                suffix = "." + access.getNameAsString() + suffix;
                current = Nodes.unwrap(access.getScope());
            } else if (current instanceof MethodCallExpr call
                    && call.getArguments().isEmpty()
                    && call.getScope().isPresent()) {
                boolean beanGetter = call.getNameAsString().startsWith("get") && call.getNameAsString().length() > 3;
                MethodDeclaration getter = beanGetter
                        ? Types.declaration(call).orElseGet(() -> localGetter(call))
                        : state.accessorTarget(call);
                String field = returnedField(getter);
                if (field == null
                        || !(getter.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration c)
                        || !beanGetter && !getter.isFinal() && !getter.isPrivate() && !c.isFinal()
                        || FlowFields.declaration(c, field)
                                .filter(f -> !f.isStatic() && !f.isVolatile())
                                .isEmpty()) {
                    return null;
                }
                suffix = "." + field + suffix;
                current = Nodes.unwrap(call.getScope().get());
            } else if (current instanceof ArrayAccessExpr access
                    && access.getIndex().isIntegerLiteralExpr()) {
                suffix = ".["
                        + access.getIndex().asIntegerLiteralExpr().asNumber().intValue() + "]" + suffix;
                current = Nodes.unwrap(access.getName());
            } else {
                break;
            }
        }
        return null;
    }

    // Длину массива можно сравнивать повторно до замены ссылки на массив.
    public static String symbol(Expression expression, FlowState state) {
        if (expression == null) {
            return null;
        }
        Expression value = Nodes.unwrap(expression);
        if (value instanceof FieldAccessExpr access && LENGTH.equals(access.getNameAsString())) {
            String array = key(access.getScope(), state);
            if (array != null) {
                return array + ".length";
            }
        }
        if (value instanceof MethodCallExpr call) {
            return IntegralProjection.symbol(call, state);
        }
        return key(value, state);
    }

    public static boolean simpleReceiver(MethodCallExpr call) {
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        return scope == null || scope.isThisExpr() && scope.asThisExpr().getTypeName().isEmpty()
                || scope.isNameExpr() || scope instanceof FieldAccessExpr access && access.getScope().isThisExpr();
    }

    /** Возвращает запись получателя вызова, например errors или this.items. */
    public static Optional<String> receiverOf(MethodCallExpr call) {
        return call.getScope()
                .map(Nodes::unwrap)
                .filter(scope -> scope.isNameExpr()
                        || scope.isFieldAccessExpr()
                                && scope.asFieldAccessExpr().getScope().isThisExpr())
                .map(Expression::toString);
    }

    // Objects.requireNonNull(x) либо статически импортированный requireNonNull(x), но не list.notEmpty(x)
    public static boolean isStaticStyle(MethodCallExpr call, FlowState state) {
        Optional<Expression> scope = call.getScope();
        if (scope.isEmpty()) {
            return true;
        }
        if (scope.get() instanceof NameExpr name) {
            return !state.has(name.getNameAsString())
                    && Character.isUpperCase(name.getNameAsString().charAt(0));
        }
        // org.springframework.util.Assert.notNull(...): класс назван вместе с пакетом
        return scope.get() instanceof FieldAccessExpr type
                && Character.isUpperCase(type.getNameAsString().charAt(0))
                && isPackageName(type.getScope(), state);
    }

    // org.springframework.util: цепочка имен со строчной буквы, которая начинается не с переменной
    private static boolean isPackageName(Expression expression, FlowState state) {
        Expression current = expression;
        while (current instanceof FieldAccessExpr part) {
            if (!Character.isLowerCase(part.getNameAsString().charAt(0))) {
                return false;
            }
            current = part.getScope();
        }
        return current instanceof NameExpr root
                && Character.isLowerCase(root.getNameAsString().charAt(0))
                && !state.has(root.getNameAsString());
    }
}
