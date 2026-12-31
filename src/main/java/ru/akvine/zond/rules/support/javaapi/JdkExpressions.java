package ru.akvine.zond.rules.support.javaapi;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.type.Type;

import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StandardOverloads;
import ru.akvine.zond.rules.support.javaapi.JdkInvocation.Selection;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Типы выражений одного файла. Сохраняет только выводы, для которых полностью известен тип платформы. */
public final class JdkExpressions {
    private static final int MAX_DEPTH = 32;
    private final Map<Expression, JdkType> values = new IdentityHashMap<>();
    private final Map<MethodCallExpr, JdkMembers.Signature> factories = new IdentityHashMap<>();
    private final JdkClasses classes;
    private final Calls calls;

    @FunctionalInterface
    public interface Calls {
        public void observe(Site site, Selection selection);
    }

    public record Site(Node location, JdkType owner, String name, boolean typeAccess,
                       List<Expression> arguments, List<JdkType> values) {}

    public record Receiver(JdkType type, boolean staticAccess) {}

    public JdkExpressions(CompilationUnit unit, Calls calls) {
        this.classes = new JdkClasses(unit);
        this.calls = calls;
    }

    public JdkType written(Type input) {
        return classes.written(input);
    }

    public JdkType value(Expression expression) {
        return value(expression, 0);
    }

    public JdkType value(Expression expression, int depth) {
        Expression input = Nodes.unwrap(expression);
        if (values.containsKey(input)) {
            return values.get(input);
        }
        if (depth >= MAX_DEPTH) {
            return null;
        }
        // Ссылка на саму себя в недописанном инициализаторе не должна приводить к рекурсии.
        values.put(input, null);
        JdkType result;
        try {
            result = compute(input, depth + 1);
        } catch (TypeNotPresentException | LinkageError | SecurityException unavailable) {
            return null;
        }
        values.put(input, result);
        return result;
    }

    public JdkType compute(Expression input, int depth) {
        if (input.isNullLiteralExpr()) {
            return JdkType.NULL_LITERAL;
        }
        if (input.isLiteralExpr()) {
            return JdkType.of(StandardOverloads.named(LocalTypes.typeOf(input).orElse("")));
        }
        if (input.isInstanceOfExpr()) {
            return JdkType.of(boolean.class);
        }
        if (input.isClassExpr()) {
            return JdkType.of(Class.class);
        }
        if (input.isCastExpr()) {
            return written(input.asCastExpr().getType());
        }
        if (input instanceof ArrayCreationExpr array) {
            JdkType element = written(array.getElementType());
            return element == null ? null : element.array(array.getLevels().size());
        }
        if (input.isArrayAccessExpr()) {
            JdkType array = value(input.asArrayAccessExpr().getName(), depth);
            return array == null ? null : array.component();
        }
        if (input instanceof ObjectCreationExpr creation) {
            JdkType owner = written(creation.getType());
            if (owner == null || creation.getAnonymousClassBody().isPresent() || creation.getScope().isPresent()) {
                return null;
            }
            return call(creation.getType().getName(), owner, JdkMembers.CONSTRUCTOR, true, creation.getArguments(), depth);
        }
        if (input instanceof MethodCallExpr call && call.getScope().isPresent()) {
            Receiver receiver = receiver(call.getScope().get(), depth);
            if (receiver != null) {
                return call(call.getName(), receiver.type(), call.getNameAsString(), receiver.staticAccess(),
                        call.getArguments(), depth);
            }
        }
        if (input.isNameExpr() || input.isFieldAccessExpr()) {
            return reference(input, depth);
        }
        if (input instanceof BinaryExpr binary) {
            return binary(binary, depth);
        }
        if (input instanceof UnaryExpr unary) {
            JdkType operand = value(unary.getExpression(), depth);
            if (operand == null || operand.isNull()) {
                return null;
            }
            return switch (unary.getOperator()) {
                case LOGICAL_COMPLEMENT -> JdkType.of(boolean.class);
                case MINUS, PLUS, BITWISE_COMPLEMENT -> JdkType.of(JavaConversions.promote(operand.raw()));
                default -> operand;
            };
        }
        return null;
    }

    public JdkType reference(Expression input, int depth) {
        Node declaration = LocalTypes.findDeclaration(input).orElse(null);
        if (declaration == null && input.isNameExpr()) {
            declaration = ConstantDeclarations.externalField(input).orElse(null);
        }
        if (declaration != null) {
            Type declared = LibraryTypes.declarationType(declaration).orElse(null);
            if (declaration instanceof VariableDeclarator variable && variable.getType().isVarType()) {
                return variable.getInitializer().map(initial -> value(initial, depth)).orElse(null);
            }
            JdkType type = written(declared);
            return type != null && declaration instanceof Parameter parameter && parameter.isVarArgs()
                    ? type.array(1) : type;
        }
        if (!(input instanceof FieldAccessExpr access)) {
            return null;
        }
        Receiver receiver = receiver(access.getScope(), depth);
        if (receiver == null) {
            return null;
        }
        JdkType owner = receiver.type();
        if (owner.raw().isArray() && access.getNameAsString().equals("length")) {
            return JdkType.of(int.class);
        }
        Field field = JdkMembers.of(owner.raw()).field(access.getNameAsString());
        return field == null ? null : owner.resolve(field.getGenericType());
    }

    public Receiver receiver(Expression expression, int depth) {
        Expression scope = Nodes.unwrap(expression);
        if (scope.isTypeExpr()) {
            JdkType declared = written(scope.asTypeExpr().getType());
            return declared == null ? null : new Receiver(declared, true);
        }
        JdkType type = value(scope, depth);
        if (type != null && !type.isNull() && !type.raw().isPrimitive()) {
            return new Receiver(type, false);
        }
        if (!scope.isNameExpr() && !scope.isFieldAccessExpr()) {
            return null;
        }
        String qualifier = ConstantDeclarations.qualifier(scope);
        if (qualifier.isEmpty()) {
            return null;
        }
        Class<?> owner = classes.resolve(scope, qualifier);
        return owner == null ? null : new Receiver(JdkType.of(owner), true);
    }

    public JdkType call(Node location, JdkType owner, String name, boolean typeAccess,
                        List<Expression> arguments, int depth) {
        List<JdkType> inputs = new ArrayList<>(arguments.size());
        for (Expression argument : arguments) {
            inputs.add(value(argument, depth));
        }
        Selection selection = JdkInvocation.select(owner, name, typeAccess, arguments, inputs);
        if (selection.failure() == JdkInvocation.Failure.UNKNOWN_METHOD && typeAccess
                && protectedAccess(location, owner.raw(), name, inputs.size())) {
            return null;
        }
        if (selection.possible().size() == 1 && location.getParentNode().orElse(null) instanceof MethodCallExpr call) {
            JdkMembers.Signature signature = selection.possible().getFirst();
            if (GenericResults.conflictingArguments(owner, signature, arguments, inputs, this)) {
                selection = Selection.invalid(JdkInvocation.Failure.ARGUMENTS);
            } else if (signature.executable().getTypeParameters().length > 0) {
                factories.put(call, signature);
            }
        }
        calls.observe(new Site(location, owner, name, typeAccess, arguments, inputs), selection);
        return selection.result();
    }

    public boolean protectedAccess(Node location, Class<?> receiver, String name, int arity) {
        for (Class<?> base = receiver; base != null; base = base.getSuperclass()) {
            for (Method method : base.getDeclaredMethods()) {
                int access = method.getModifiers();
                if (Modifier.isStatic(access) && Modifier.isProtected(access) && method.getName().equals(name)
                        && (method.getParameterCount() == arity || method.isVarArgs())
                        && inheritedAccess(location, base)) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean inheritedAccess(Node location, Class<?> base) {
        ProjectDeclarations project = ProjectDeclarations.of(location);
        for (Node scope = location; scope != null; scope = scope.getParentNode().orElse(null)) {
            if (scope instanceof ObjectCreationExpr anonymous && anonymous.getAnonymousClassBody().isPresent()) {
                JdkType parent = written(anonymous.getType());
                if (parent == null || base.isAssignableFrom(parent.raw())) {
                    return true;
                }
            }
            if (scope instanceof TypeDeclaration<?> type) {
                if (extendsPlatform(type, base, project)) {
                    return true;
                }
                for (TypeDeclaration<?> parent : project.ancestors(type)) {
                    if (extendsPlatform(parent, base, project)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static boolean extendsPlatform(TypeDeclaration<?> owner, Class<?> base, ProjectDeclarations project) {
        if (!owner.isClassOrInterfaceDeclaration() || owner.asClassOrInterfaceDeclaration().isInterface()) {
            return false;
        }
        for (ClassOrInterfaceType parent : owner.asClassOrInterfaceDeclaration().getExtendedTypes()) {
            if (project.find(parent.getNameWithScope(), owner).isPresent()) {
                continue;
            }
            CompilationUnit unit = owner.findCompilationUnit().orElse(null);
            JdkType known = unit == null ? null : new JdkClasses(unit).written(parent);
            if (known == null || base.isAssignableFrom(known.raw())) {
                return true;
            }
        }
        return false;
    }

    public GenericResults.Conflict genericConflict(Expression input, JdkType target) {
        if (Nodes.unwrap(input) instanceof MethodCallExpr call) {
            return GenericResults.check(call, factories.get(call), target, this);
        }
        return null;
    }

    public JdkType binary(BinaryExpr expression, int depth) {
        JdkType left = value(expression.getLeft(), depth);
        JdkType right = value(expression.getRight(), depth);
        return switch (expression.getOperator()) {
            case EQUALS, NOT_EQUALS, LESS, LESS_EQUALS, GREATER, GREATER_EQUALS, AND, OR -> JdkType.of(boolean.class);
            case LEFT_SHIFT, SIGNED_RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT ->
                    left == null || left.isNull() ? null : JdkType.of(JavaConversions.promote(left.raw()));
            default -> {
                if (expression.getOperator() == BinaryExpr.Operator.PLUS
                        && (left != null && left.raw() == String.class || right != null && right.raw() == String.class)) {
                    yield JdkType.of(String.class);
                }
                yield left == null || right == null || left.isNull() || right.isNull() ? null
                        : JdkType.of(JavaConversions.promote(left.raw(), right.raw()));
            }
        };
    }
}
