package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ConstructorSelection;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.PersistenceAccessors;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Связь между пойманным объектом и новой обёрткой после нормального выхода из конструктора. */
public final class ExceptionConstructors {
    public enum Link {
        LOST, RETAINED, UNKNOWN;

        public Link union(Link other) {
            if (this == RETAINED || other == RETAINED) {
                return RETAINED;
            }
            return this == UNKNOWN || other == UNKNOWN ? UNKNOWN : LOST;
        }
    }

    private static final Set<String> TEXT = Set.of("getMessage", "getLocalizedMessage", "toString");
    private static final int MAX_CONSTRUCTORS = 32;
    private static final int MAX_EXPRESSIONS = 128;
    private static final int MAX_DEPTH = 12;
    private int constructors;
    private int expressions;

    public record Result(Link cause, Link suppressed, boolean suppressionDisabled, boolean exited) {
        public static final Result UNKNOWN = new Result(Link.UNKNOWN, false);
        public static final Result LOST = new Result(Link.LOST, false);

        public Result(Link cause, boolean suppressionDisabled) {
            this(cause, Link.LOST, suppressionDisabled, false);
        }

        public Link link() {
            return cause.union(suppressed);
        }

        public Result normal() {
            return exited ? new Result(cause, suppressed, suppressionDisabled, false) : this;
        }
    }

    public record Frame(ArgumentFacts facts, Map<String, Link> names, Map<String, Link> fields) {
        public Frame(ArgumentFacts facts) {
            this(facts, new HashMap<>(), new HashMap<>());
        }
    }

    public Result inspect(ObjectCreationExpr creation, List<ExceptionCauses.Value> values, ArgumentFacts facts) {
        if (creation.getAnonymousClassBody().isPresent()) {
            return Result.UNKNOWN;
        }
        return inspect(creation.getType(), creation.getArguments(), values, facts);
    }

    public Result inspect(ClassOrInterfaceType type, List<Expression> args, List<ExceptionCauses.Value> values,
                          ArgumentFacts facts) {
        TypeDeclaration<?> owner = declaration(type);
        if (owner == null) {
            return Result.UNKNOWN;
        }
        List<Link> arguments = values.stream().map(value -> value.saved() ? Link.RETAINED : Link.LOST).toList();
        return invoke(owner, args, arguments, facts, MAX_DEPTH);
    }

    public Result invoke(TypeDeclaration<?> owner, List<Expression> args, List<Link> values, ArgumentFacts caller, int depth) {
        if (depth <= 0 || ++constructors > MAX_CONSTRUCTORS) {
            return Result.UNKNOWN;
        }
        ConstructorDeclaration constructor = ConstructorSelection.choose(owner.getConstructors(), args).orElse(null);
        if (constructor == null || constructor.getParameters().size() != values.size()) {
            return Result.UNKNOWN;
        }
        Frame frame = new Frame(caller.invoke(args, constructor));
        for (int i = 0; i < values.size(); i++) {
            frame.names().put(constructor.getParameter(i).getNameAsString(), values.get(i));
        }
        Result created = execute(constructor.getBody(), owner, frame, Result.LOST, depth).normal();
        if (created.suppressed() == Link.RETAINED || created.cause() == Link.UNKNOWN) {
            return created;
        }
        for (MethodDeclaration method : DeclaredMembers.of(owner).methods("getCause")) {
            if (method.getParameters().isEmpty() && !method.isStatic()) {
                Link actual = accessor(method, frame, created.cause(), depth - 1);
                return new Result(actual, created.suppressed(), created.suppressionDisabled(), false);
            }
        }
        return created;
    }

    public Link accessor(MethodDeclaration method, Frame constructor, Link inherited, int depth) {
        Frame getter = new Frame(new ArgumentFacts(), new HashMap<>(constructor.fields()), constructor.fields());
        ExceptionFactoryBody body = ExceptionFactoryBody.select(method, getter.facts());
        if (body == null || body.result() == null || body.thrown() || !body.operations().isEmpty()) {
            return Link.UNKNOWN;
        }
        Expression result = Nodes.unwrap(body.result());
        if (result instanceof MethodCallExpr call && call.getNameAsString().equals("getCause")
                && call.getScope().filter(Expression::isSuperExpr).isPresent()) {
            return inherited;
        }
        return evaluate(result, getter, depth);
    }

    public Result execute(Statement step, TypeDeclaration<?> owner, Frame frame, Result prior, int depth) {
        if (step.isEmptyStmt() || prior.suppressed() == Link.RETAINED) {
            return prior;
        }
        if (depth <= 0 || ++expressions > MAX_EXPRESSIONS) {
            return Result.UNKNOWN;
        }
        if (step.isReturnStmt()) {
            return new Result(prior.cause(), prior.suppressed(), prior.suppressionDisabled(), true);
        }
        if (step.isBlockStmt()) {
            Result current = prior;
            for (Statement statement : step.asBlockStmt().getStatements()) {
                current = execute(statement, owner, frame, current, depth - 1);
                if (current.exited() || current.link() == Link.UNKNOWN) {
                    break;
                }
            }
            return current;
        }
        if (step instanceof ExplicitConstructorInvocationStmt next) {
            TypeDeclaration<?> target = next.isThis() ? owner : parent(owner);
            Result forwarded = forward(target, next.getArguments(), frame, depth - 1);
            if (!next.isThis() && target == null && next.getArguments().size() == 4 && standardParent(owner)) {
                boolean disabled = frame.facts().condition(next.getArgument(2)).filter(flag -> !flag).isPresent();
                return new Result(forwarded.link(), disabled);
            }
            return forwarded;
        }
        if (step instanceof IfStmt branch) {
            Boolean condition = frame.facts().condition(branch.getCondition()).orElse(null);
            if (condition == null) {
                return Result.UNKNOWN;
            }
            Statement selected = condition ? branch.getThenStmt() : branch.getElseStmt().orElse(null);
            return selected == null ? prior : execute(selected, owner, frame, prior, depth - 1);
        }
        if (step.isExpressionStmt()) {
            Expression operation = step.asExpressionStmt().getExpression();
            Link updated = update(operation, frame, prior.suppressionDisabled(), depth - 1);
            if (operation instanceof MethodCallExpr call && call.getNameAsString().equals("addSuppressed")) {
                return new Result(prior.cause(), prior.suppressed().union(updated), prior.suppressionDisabled(), false);
            }
            return new Result(prior.cause().union(updated), prior.suppressed(), prior.suppressionDisabled(), false);
        }
        return Result.UNKNOWN;
    }

    public static boolean standardParent(TypeDeclaration<?> owner) {
        if (!(owner instanceof ClassOrInterfaceDeclaration type) || type.getExtendedTypes().size() != 1) {
            return false;
        }
        ClassOrInterfaceType parent = type.getExtendedTypes().get(0);
        String name = parent.getNameAsString();
        return Set.of("Throwable", "Exception", "RuntimeException", "Error").contains(name)
                && LibraryTypes.compatible(parent, "java.lang." + name);
    }

    public Result forward(TypeDeclaration<?> target, List<Expression> args, Frame frame, int depth) {
        if (depth <= 0) {
            return Result.UNKNOWN;
        }
        List<Link> forwarded = new ArrayList<>(args.size());
        Link result = Link.LOST;
        for (Expression expression : args) {
            Link value = evaluate(expression, frame, depth - 1);
            result = result.union(value);
            forwarded.add(value);
        }
        return target == null ? new Result(result, false) : invoke(target, args, forwarded, frame.facts(), depth - 1);
    }

    public Link update(Expression step, Frame frame, boolean suppressionDisabled, int depth) {
        Map<String, Link> names = frame.names();
        if (step instanceof VariableDeclarationExpr locals) {
            for (VariableDeclarator local : locals.getVariables()) {
                names.put(local.getNameAsString(), local.getInitializer()
                        .map(value -> evaluate(value, frame, depth)).orElse(Link.UNKNOWN));
            }
            return Link.LOST;
        }
        if (step instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            Link value = evaluate(assignment.getValue(), frame, depth);
            if (assignment.getTarget() instanceof NameExpr name && names.containsKey(name.getNameAsString())) {
                names.put(name.getNameAsString(), value);
                return Link.LOST;
            }
            String field = PersistenceAccessors.field(assignment.getTarget()).orElse(null);
            if (field != null) {
                frame.fields().put(field, value);
                return Link.LOST;
            }
            return value == Link.LOST ? Link.LOST : Link.UNKNOWN;
        }
        if (step instanceof MethodCallExpr call && call.getArguments().size() == 1
                && (call.getNameAsString().equals("initCause") || call.getNameAsString().equals("addSuppressed"))
                && (call.getScope().isEmpty() || call.getScope().get().isThisExpr() || call.getScope().get().isSuperExpr())) {
            if (suppressionDisabled && call.getNameAsString().equals("addSuppressed")) {
                return Link.LOST;
            }
            return evaluate(call.getArgument(0), frame, depth);
        }
        return Link.UNKNOWN;
    }

    public Link evaluate(Expression expression, Frame frame, int depth) {
        if (depth <= 0 || ++expressions > MAX_EXPRESSIONS) {
            return Link.UNKNOWN;
        }
        Expression value = Nodes.unwrap(expression);
        if (value instanceof NameExpr name) {
            return frame.names().getOrDefault(name.getNameAsString(), Link.UNKNOWN);
        }
        if (value.isFieldAccessExpr()) {
            String name = PersistenceAccessors.field(value).orElse("");
            return frame.fields().getOrDefault(name, Link.UNKNOWN);
        }
        if (value.isCastExpr()) {
            return evaluate(value.asCastExpr().getExpression(), frame, depth - 1);
        }
        if (value.isLiteralExpr() || value.isBinaryExpr() || value.isClassExpr() || value.isUnaryExpr()) {
            return Link.LOST;
        }
        if (value instanceof ConditionalExpr choice) {
            Boolean condition = frame.facts().condition(choice.getCondition()).orElse(null);
            if (condition != null) {
                return evaluate(condition ? choice.getThenExpr() : choice.getElseExpr(), frame, depth - 1);
            }
            Link whenTrue = evaluate(choice.getThenExpr(), frame, depth - 1);
            Link whenFalse = evaluate(choice.getElseExpr(), frame, depth - 1);
            return whenTrue == whenFalse ? whenTrue : Link.UNKNOWN;
        }
        if (value instanceof ObjectCreationExpr nested && nested.getAnonymousClassBody().isEmpty()) {
            return forward(declaration(nested.getType()), nested.getArguments(), frame, depth - 1).link();
        }
        if (value instanceof MethodCallExpr call) {
            String method = call.getNameAsString();
            if (TEXT.contains(method) && call.getArguments().isEmpty()
                    || (method.equals("format") || method.equals("valueOf"))
                    && MethodCalls.isStaticCallOn(call, "java.lang.String")) {
                return Link.LOST;
            }
            if (method.equals("requireNonNull") && !call.getArguments().isEmpty()
                    && MethodCalls.isStaticCallOn(call, "java.util.Objects")) {
                return evaluate(call.getArgument(0), frame, depth - 1);
            }
            MethodDeclaration target = CallFrame.target(call);
            if (target != null) {
                Frame nested = new Frame(frame.facts().invoke(call, target));
                ExceptionFactoryBody body = ExceptionFactoryBody.select(target, nested.facts());
                if (body != null && !body.thrown() && body.operations().isEmpty() && body.result() != null) {
                    for (int i = 0; i < call.getArguments().size(); i++) {
                        nested.names().put(target.getParameter(i).getNameAsString(),
                                evaluate(call.getArgument(i), frame, depth - 1));
                    }
                    return evaluate(body.result(), nested, depth - 1);
                }
            }
        }
        return Link.UNKNOWN;
    }

    public static TypeDeclaration<?> declaration(ClassOrInterfaceType type) {
        return ProjectDeclarations.of(type).find(type.getNameWithScope(), type).orElse(null);
    }

    public static TypeDeclaration<?> parent(TypeDeclaration<?> owner) {
        if (owner instanceof ClassOrInterfaceDeclaration type && type.getExtendedTypes().size() == 1) {
            return declaration(type.getExtendedTypes().get(0));
        }
        return null;
    }
}
