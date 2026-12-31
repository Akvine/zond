package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.type.Type;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Значения одного вызова. Переданное число и результат последующей записи в параметр различаются. */
public final class InvocationNumbers {
    private final Map<Node, Object> parameters = new IdentityHashMap<>();
    private final ArgumentFacts facts = new ArgumentFacts();
    private final ConstantEvaluator evaluator = ConstantEvaluator.contextual(this::resolve);
    private final CallGraph graph;
    private final Effort effort;
    private final Node owner;
    private final int depth;
    private LocalDefinitions definitions;

    public static final class Effort {
        private int remaining = 256;
        private int nesting;
    }

    public InvocationNumbers(CallGraph graph, Node owner) {
        this(graph, owner, new Effort(), 0);
    }

    public InvocationNumbers(CallGraph graph, Node owner, Effort effort, int depth) {
        this.graph = graph;
        this.owner = owner;
        this.effort = effort;
        this.depth = depth;
    }

    public static boolean scalar(Type type) {
        return type.isPrimitiveType() || switch (LocalTypes.typeName(type)) {
            case "Long", "Integer", "Short", "Byte", "Character", "Boolean", "Number" -> true;
            default -> false;
        };
    }

    public InvocationNumbers enter(MethodCallExpr site, MethodDeclaration target) {
        InvocationNumbers child = new InvocationNumbers(graph, target, effort, depth + 1);
        for (int i = 0; i < Math.min(site.getArguments().size(), target.getParameters().size()); i++) {
            Parameter parameter = target.getParameter(i);
            if (!parameter.isVarArgs() && scalar(parameter.getType())) {
                Object actual = value(site.getArgument(i));
                if (actual != null) {
                    Object parameterValue = ConstantArithmetic.convert(parameter.getType().asString(), actual);
                    child.parameters.put(parameter, parameterValue);
                    child.facts.bind(parameter, ConstantArithmetic.result(parameterValue));
                }
            }
        }
        child.conditions();
        return child;
    }

    /** Сначала читаем условие до записи, затем пересчитываем достигающие определения с учётом выбранной ветви. */
    public void conditions() {
        if (owner == null || effort.remaining <= 0) {
            return;
        }
        for (IfStmt branch : owner.findAll(IfStmt.class)) {
            if (effort.remaining <= 0) {
                break;
            }
            if (!Nodes.isInNestedScope(branch, owner) && value(branch.getCondition()) instanceof Boolean answer) {
                facts.assume(branch.getCondition(), answer);
                definitions = null;
            }
        }
    }

    public boolean reachable(Node site) {
        return facts.reachable(site, owner);
    }

    public Object value(Expression input) {
        return evaluator.value(input).orElse(null);
    }

    public Integer integer(Expression input) {
        Object result = value(input);
        return result instanceof Integer || result instanceof Byte || result instanceof Short
                ? ((Number) result).intValue() : null;
    }

    public Optional<Object> resolve(Expression input) {
        if (--effort.remaining < 0 || effort.nesting >= 20) {
            return Optional.empty();
        }
        effort.nesting++;
        try {
            if (input instanceof NameExpr name) {
                return Optional.ofNullable(read(name));
            }
            if (input instanceof MethodCallExpr call) {
                return Optional.ofNullable(method(call));
            }
            if (input instanceof UnaryExpr update && ReachingDefinitions.isUpdate(update)) {
                return Optional.ofNullable(update.isPostfix() ? value(update.getExpression()) : changed(update));
            }
            if (input instanceof AssignExpr assignment) {
                return Optional.ofNullable(changed(assignment));
            }
            return Optional.empty();
        } finally {
            effort.nesting--;
        }
    }

    public LocalDefinitions definitions(Node input) {
        if (definitions == null) {
            definitions = new LocalDefinitions(owner == null ? input : owner, facts);
        }
        return definitions;
    }

    public Object read(NameExpr name) {
        Node variable = LocalTypes.findDeclaration(name).orElse(null);
        if (variable == null || !ConstantValues.isReassigned(variable)) {
            return parameters.get(variable);
        }
        Set<Node> writes = definitions(name).reaching(name);
        if (writes.size() != 1) {
            return null;
        }
        Node write = writes.iterator().next();
        if (write == variable && variable instanceof Parameter) {
            return parameters.get(variable);
        }
        Object result;
        if (write instanceof AssignExpr assignment) {
            result = changed(assignment);
        } else if (write instanceof UnaryExpr update) {
            result = changed(update);
        } else if (write == variable && variable instanceof VariableDeclarator declarator) {
            result = declarator.getInitializer().map(this::value).orElse(null);
        } else {
            return null;
        }
        String type = LocalTypes.typeOf(name).orElse("");
        return ConstantArithmetic.convert(type, result);
    }

    public Object changed(UnaryExpr update) {
        BinaryExpr.Operator operation = switch (update.getOperator()) {
            case PREFIX_INCREMENT, POSTFIX_INCREMENT -> BinaryExpr.Operator.PLUS;
            default -> BinaryExpr.Operator.MINUS;
        };
        return ConstantArithmetic.binary(operation, value(update.getExpression()), 1).orElse(null);
    }

    public Object changed(AssignExpr assignment) {
        Object right = value(assignment.getValue());
        if (assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            return right;
        }
        Object left = value(assignment.getTarget());
        return assignment.getOperator().toBinaryOperator()
                .flatMap(operator -> ConstantArithmetic.binary(operator, left, right)).orElse(null);
    }

    public Object method(MethodCallExpr call) {
        if (JavaApiTypes.isMath(call)) {
            return IntegralMath.result(call, this::value);
        }
        if (call.getArguments().isEmpty() && call.getNameAsString().equals("intValue") && call.getScope().isPresent()
                && value(call.getScope().get()) instanceof Number number) {
            return number.intValue();
        }
        if (depth >= 8 || graph.declarationOf(call).isEmpty()) {
            return null;
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.size() != 1 || targets.getFirst() == owner || !scalar(targets.getFirst().getType())) {
            return null;
        }
        MethodDeclaration target = targets.getFirst();
        InvocationNumbers child = enter(call, target);
        Object result = null;
        for (Expression exit : InvocationFrame.returns(target)) {
            if (child.reachable(exit)) {
                Object computed = child.value(exit);
                if (computed == null || result != null && !result.equals(computed)) {
                    return null;
                }
                result = computed;
            }
        }
        return ConstantArithmetic.convert(target.getType().asString(), result);
    }
}
