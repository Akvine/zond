package ru.akvine.zond.rules.support.binding;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Собирает варианты ключа без вызова кода проекта, форматтеров и методов toString(). */
public final class PropertyKeyExpression {
    private static final Set<String> NUMBERS = Set.of("int", "Integer", "long", "Long", "short", "Short", "byte", "Byte");
    private static final int MAX_DEPTH = 14;
    private static final int MAX_VARIANTS = 12;
    private static final int MAX_EXPRESSIONS = 96;
    private static final int MAX_ARGUMENTS = 24;
    private static final Pattern DIRECTIVE = Pattern.compile("%(?:(\\d{1,4})\\$|(<))?([sSd%])");

    private final ProjectClasses classes;
    private final Map<Node, Integer> slots = new IdentityHashMap<>();
    private int visited;

    public PropertyKeyExpression(ProjectClasses classes) {
        this.classes = classes;
    }

    public List<PropertyKeyPattern> patterns(Expression input) {
        return resolve(input, Map.of(), MAX_DEPTH).stream().filter(PropertyKeyPattern::usable).distinct().toList();
    }

    private List<PropertyKeyPattern> resolve(Expression input, Map<Parameter, List<PropertyKeyPattern>> parameters,
                                              int depth) {
        if (depth <= 0 || ++visited > MAX_EXPRESSIONS) {
            return List.of();
        }
        Expression value = Nodes.unwrap(input);
        if (value instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
            return join(resolve(binary.getLeft(), parameters, depth - 1), resolve(binary.getRight(), parameters, depth - 1));
        }
        if (value instanceof ConditionalExpr choice) {
            Optional<Boolean> condition = ConstantValues.condition(choice.getCondition());
            if (condition.isPresent()) {
                return resolve(condition.get() ? choice.getThenExpr() : choice.getElseExpr(), parameters, depth - 1);
            }
            List<PropertyKeyPattern> variants = new ArrayList<>(resolve(choice.getThenExpr(), parameters, depth - 1));
            variants.addAll(resolve(choice.getElseExpr(), parameters, depth - 1));
            return variants.size() <= MAX_VARIANTS ? variants : List.of();
        }
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        if (declared instanceof Parameter parameter && parameters.containsKey(parameter)) {
            return parameters.get(parameter);
        }
        if (declared instanceof VariableDeclarator local
                && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                && local.getInitializer().isPresent() && !ConstantValues.isReassigned(local)) {
            return resolve(local.getInitializer().get(), parameters, depth - 1);
        }
        if (value instanceof MethodCallExpr call) {
            List<PropertyKeyPattern> result = method(call, parameters, depth - 1);
            if (!result.isEmpty()) {
                return result;
            }
        }
        Optional<String> constant = constant(value);
        if (constant.isPresent()) {
            return fixed(constant.get());
        }
        boolean numeric = LocalTypes.typeOf(value).filter(NUMBERS::contains).isPresent();
        Node identity = declared != null && !ConstantValues.isReassigned(declared) ? declared : value;
        return symbolic(identity, numeric);
    }

    private List<PropertyKeyPattern> method(MethodCallExpr call, Map<Parameter, List<PropertyKeyPattern>> scope,
                                             int depth) {
        List<Expression> args = call.getArguments();
        if (args.size() > MAX_ARGUMENTS || depth <= 0) {
            return List.of();
        }
        String method = call.getNameAsString();
        Expression receiver = call.getScope().orElse(null);
        if (method.equals("format") && !args.isEmpty() && MethodCalls.isStaticCallOn(call, "java.lang.String")) {
            int start = locale(args.getFirst()) ? 1 : 0;
            return args.size() > start ? format(args.get(start), args.subList(start + 1, args.size()), scope, depth)
                    : List.of();
        }
        if (method.equals("formatted") && receiver != null
                && LocalTypes.typeOf(receiver).filter(type -> !type.equals("String")).isEmpty()) {
            return format(receiver, args, scope, depth);
        }
        if (method.equals("join") && args.size() >= 2 && MethodCalls.isStaticCallOn(call, "java.lang.String")) {
            Optional<String> delimiter = constant(args.getFirst());
            if (delimiter.isEmpty()) {
                return List.of();
            }
            List<PropertyKeyPattern> result = fixed("");
            for (int i = 1; i < args.size() && !result.isEmpty(); i++) {
                if (i > 1) {
                    result = join(result, fixed(delimiter.get()));
                }
                result = join(result, resolve(args.get(i), scope, depth));
            }
            return result;
        }
        if (method.equals("concat") && receiver != null && args.size() == 1
                && LocalTypes.typeOf(receiver).filter(type -> !type.equals("String")).isEmpty()) {
            return join(resolve(receiver, scope, depth), resolve(args.getFirst(), scope, depth));
        }
        if (method.equals("toString") && receiver != null && args.isEmpty()) {
            return builder(receiver, scope, depth);
        }
        if (args.size() == 1 && (method.equals("toString") && (MethodCalls.isStaticCallOn(call, "java.lang.Integer")
                || MethodCalls.isStaticCallOn(call, "java.lang.Long"))
                || method.equals("valueOf") && MethodCalls.isStaticCallOn(call, "java.lang.String")
                || method.equals("requireNonNull") && MethodCalls.isStaticCallOn(call, "java.util.Objects"))) {
            return resolve(args.getFirst(), scope, depth);
        }
        return helper(call, scope, depth);
    }

    private List<PropertyKeyPattern> format(Expression pattern, List<Expression> args,
                                             Map<Parameter, List<PropertyKeyPattern>> scope, int depth) {
        String template = constant(pattern).orElse("");
        if (template.isEmpty() || template.length() > 512) {
            return List.of();
        }
        int next = 0;
        int previous = -1;
        int start = 0;
        int directives = 0;
        List<PropertyKeyPattern> result = fixed("");
        Matcher matcher = DIRECTIVE.matcher(template);
        while (matcher.find()) {
            String part = template.substring(start, matcher.start());
            if (part.contains("%") || ++directives > MAX_ARGUMENTS) {
                return List.of();
            }
            result = join(result, fixed(part));
            start = matcher.end();
            String conversion = matcher.group(3);
            if (conversion.equals("%")) {
                result = join(result, fixed("%"));
                continue;
            }
            if (matcher.group(2) == null) {
                previous = matcher.group(1) == null ? next++ : Integer.parseInt(matcher.group(1)) - 1;
            }
            if (previous < 0 || previous >= args.size()) {
                return List.of();
            }
            Expression argument = args.get(previous);
            List<PropertyKeyPattern> value = resolve(argument, scope, depth);
            if (conversion.equals("d") && value.size() == 1 && value.getFirst().parts().size() == 1
                    && !value.getFirst().parts().getFirst().fixed()) {
                value = List.of(PropertyKeyPattern.hole(value.getFirst().parts().getFirst().slot(), true));
            }
            result = join(result, value);
        }
        String tail = template.substring(start);
        return tail.contains("%") ? List.of() : join(result, fixed(tail));
    }

    private List<PropertyKeyPattern> builder(Expression receiver, Map<Parameter, List<PropertyKeyPattern>> scope,
                                              int depth) {
        List<Expression> reversed = new ArrayList<>();
        Expression part = Nodes.unwrap(receiver);
        while (part instanceof MethodCallExpr call && call.getNameAsString().equals("append")
                && call.getArguments().size() == 1 && call.getScope().isPresent() && reversed.size() < MAX_ARGUMENTS) {
            reversed.add(call.getArgument(0));
            part = Nodes.unwrap(call.getScope().get());
        }
        if (!(part instanceof ObjectCreationExpr object)
                || !Set.of("StringBuilder", "StringBuffer").contains(object.getType().getNameAsString())
                || object.getArguments().size() > 1 || classes.resolve(object.getType()).isPresent()) {
            return List.of();
        }
        List<PropertyKeyPattern> result = fixed("");
        if (!object.getArguments().isEmpty() && LocalTypes.typeOf(object.getArgument(0)).filter(NUMBERS::contains).isEmpty()) {
            result = resolve(object.getArgument(0), scope, depth);
        }
        for (Expression input : reversed.reversed()) {
            result = join(result, resolve(input, scope, depth));
        }
        return result;
    }

    private List<PropertyKeyPattern> helper(MethodCallExpr call, Map<Parameter, List<PropertyKeyPattern>> scope,
                                             int depth) {
        Optional<ClassOrInterfaceDeclaration> owner;
        if (call.getScope().isEmpty() || call.getScope().get().isThisExpr()) {
            owner = call.findAncestor(ClassOrInterfaceDeclaration.class);
        } else {
            Expression receiver = call.getScope().get();
            owner = LibraryTypes.declared(receiver).flatMap(type -> type.toClassOrInterfaceType())
                    .flatMap(classes::resolve);
        }
        MethodDeclaration method = owner.flatMap(type -> MethodCalls.findCallee(call, type)).orElse(null);
        if (method == null || method.getParameters().size() != call.getArguments().size()
                || method.getBody().isEmpty() || !LocalTypes.typeName(method.getType()).equals("String")) {
            return List.of();
        }
        List<Statement> statements = method.getBody().get().getStatements();
        if (statements.isEmpty() || statements.size() > 8 || !(statements.getLast() instanceof ReturnStmt result)
                || result.getExpression().isEmpty()) {
            return List.of();
        }
        for (int i = 0; i < statements.size() - 1; i++) {
            Statement statement = statements.get(i);
            if (!statement.isExpressionStmt() || !statement.asExpressionStmt().getExpression().isVariableDeclarationExpr()) {
                return List.of();
            }
        }
        Map<Parameter, List<PropertyKeyPattern>> arguments = new IdentityHashMap<>();
        for (int i = 0; i < method.getParameters().size(); i++) {
            Parameter parameter = method.getParameter(i);
            if (parameter.isVarArgs() || ConstantValues.isReassigned(parameter)) {
                return List.of();
            }
            arguments.put(parameter, resolve(call.getArgument(i), scope, depth));
        }
        return resolve(result.getExpression().get(), arguments, depth);
    }

    public static boolean locale(Expression expression) {
        return LocalTypes.typeOf(expression).filter("Locale"::equals).isPresent()
                || expression.isFieldAccessExpr()
                && Set.of("Locale", "java.util.Locale").contains(expression.asFieldAccessExpr().getScope().toString());
    }

    private Optional<String> constant(Expression expression) {
        return ConstantValues.evaluate(expression)
                .filter(value -> value instanceof String || value instanceof Number
                        || value instanceof Character || value instanceof Boolean)
                .map(Object::toString).or(() -> AnnotationValues.text(expression, classes));
    }

    private List<PropertyKeyPattern> symbolic(Node identity, boolean number) {
        return List.of(PropertyKeyPattern.hole(slots.computeIfAbsent(identity, ignored -> slots.size()), number));
    }

    private static List<PropertyKeyPattern> fixed(String value) {
        return value.length() > 512 ? List.of() : List.of(PropertyKeyPattern.text(value));
    }

    private static List<PropertyKeyPattern> join(List<PropertyKeyPattern> left, List<PropertyKeyPattern> right) {
        if (left.isEmpty() || right.isEmpty() || left.size() * right.size() > MAX_VARIANTS) {
            return List.of();
        }
        List<PropertyKeyPattern> patterns = new ArrayList<>();
        for (PropertyKeyPattern start : left) {
            for (PropertyKeyPattern end : right) {
                start.append(end).ifPresent(patterns::add);
            }
        }
        return patterns;
    }
}
