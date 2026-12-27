package ru.akvine.zond.rules.support.metrics;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Выделяем конкретные источники значений. Имя тега, совпавшее с userId, само по себе ничего не доказывает. */
public final class MetricCardinality {
    private static final Set<String> IDENTIFIERS = Set.of(
            "userid", "requestid", "traceid", "spanid", "sessionid", "transactionid", "orderid",
            "messageid", "correlationid", "invoiceid", "customerid", "paymentid", "eventid", "uuid",
            "jobexecutionid", "idempotencykey", "clientrequestid");
    private static final Set<String> FORMATS = Set.of("toString", "valueOf", "format", "formatted", "concat",
            "toLowerCase", "toUpperCase", "trim", "strip");

    private int steps;

    public record Invocation(MethodDeclaration method, MethodCallExpr call, Invocation parent) {
    }

    private MetricCardinality() {
    }

    public static boolean unbounded(Expression input) {
        return new MetricCardinality().follows(input, 0, null);
    }

    private boolean follows(Expression input, int depth, Invocation invocation) {
        if (depth > 10 || ++steps > 96) {
            return false;
        }
        Expression value = LocalTypes.initialExpression(input);
        if (value.isLiteralExpr() || MetricTypes.literal(value) != null) {
            return false;
        }
        if (value.isCastExpr()) {
            return follows(value.asCastExpr().getExpression(), depth + 1, invocation);
        }
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            Node declaration = LocalTypes.findDeclaration(value).orElse(null);
            return declaration instanceof Parameter parameter && argument(parameter, depth, invocation);
        }
        if (value.isConditionalExpr()) {
            return follows(value.asConditionalExpr().getThenExpr(), depth + 1, invocation)
                    || follows(value.asConditionalExpr().getElseExpr(), depth + 1, invocation);
        }
        if (value instanceof BinaryExpr term) {
            return term.getOperator() == BinaryExpr.Operator.PLUS
                    && (follows(term.getLeft(), depth + 1, invocation) || follows(term.getRight(), depth + 1, invocation));
        }
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        MethodDeclaration local = localMethod(call);
        if (local != null && local.getBody().isPresent()) {
            Invocation inside = new Invocation(local, call, invocation);
            return local.findAll(ReturnStmt.class).stream()
                    .filter(exit -> Evidence.method(exit).orElse(null) == local && !ConstantValues.isUnreachable(exit, local))
                    .flatMap(exit -> exit.getExpression().stream())
                    .anyMatch(returned -> follows(returned, depth + 1, inside));
        }
        String method = call.getNameAsString();
        if (call.getArguments().isEmpty()) {
            if (method.equals("randomUUID") && LibrarySymbols.on(call, "java.util.UUID")
                    || Evidence.named(call, "nanoTime", "currentTimeMillis") && LibrarySymbols.on(call, "java.lang.System")
                    || method.equals("now") && LibrarySymbols.on(call, "java.time.Instant")) {
                return true;
            }
            String type = Evidence.receiverType(call);
            if (method.equals("getMessage") || method.equals("getLocalizedMessage")) {
                return type.equals("Throwable") || type.endsWith("Exception") || type.endsWith("Error");
            }
            if (Evidence.named(call, "getRequestURI", "getRequestURL", "getQueryString", "getRemoteAddr")) {
                return call.getScope().filter(scope -> LibraryTypes.isType(scope, "jakarta.servlet.http.HttpServletRequest")
                        || LibraryTypes.isType(scope, "javax.servlet.http.HttpServletRequest")).isPresent();
            }
            if (method.startsWith("get") && identifier(method.substring(3)) || identifier(method)) {
                return call.getScope().isPresent();
            }
        }
        if (!FORMATS.contains(method)) {
            return false;
        }
        if (call.getScope().filter(scope -> follows(scope, depth + 1, invocation)).isPresent()) {
            return true;
        }
        return call.getArguments().stream().anyMatch(argument -> follows(argument, depth + 1, invocation));
    }

    private boolean argument(Parameter parameter, int depth, Invocation invocation) {
        if (!(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)) {
            return false;
        }
        int index = method.getParameters().indexOf(parameter);
        if (index < 0 || parameter.isVarArgs()) {
            return false;
        }
        if (invocation != null && invocation.method() == method) {
            return follows(invocation.call().getArgument(index), depth + 1, invocation.parent());
        }
        if (method.isPrivate()) {
            ClassOrInterfaceDeclaration owner = method.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
            if (owner != null) {
                List<MethodCallExpr> callers = owner.findAll(MethodCallExpr.class, call ->
                        call.getNameAsString().equals(method.getNameAsString()) && localMethod(call) == method
                                && MetricTypes.active(call));
                if (!callers.isEmpty()) {
                    return callers.stream().anyMatch(call -> follows(call.getArgument(index), depth + 1, null));
                }
            }
        }
        return identifier(parameter.getNameAsString())
                && Set.of("String", "UUID", "Long", "Integer", "long", "int", "CharSequence")
                .contains(parameter.getType().asString());
    }

    private MethodDeclaration localMethod(MethodCallExpr call) {
        if (call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()) {
            return null;
        }
        ClassOrInterfaceDeclaration owner = call.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null) {
            return null;
        }
        List<MethodDeclaration> candidates = owner.getMethodsByName(call.getNameAsString()).stream()
                .filter(method -> method.getParameters().size() == call.getArguments().size()).toList();
        return candidates.size() == 1 ? candidates.getFirst() : null;
    }

    private static boolean identifier(String name) {
        return IDENTIFIERS.contains(name.replace("_", "").toLowerCase(Locale.ROOT));
    }

    public static boolean bounded(MetricRegistration registration, String key) {
        MethodCallExpr site = registration.site();
        MethodDeclaration method = Evidence.method(site).orElse(null);
        if (method == null) {
            return false;
        }
        return Evidence.inside(method)
                .filter(call -> Evidence.named(call, "meterFilter") && call.getArguments().size() == 1)
                .filter(call -> Evidence.before(call, site) && !Branches.isConditionalBefore(call, site))
                .filter(call -> sameRegistry(call, registration.registry()))
                .anyMatch(call -> limits(call.getArgument(0), key, registration.name()));
    }

    public static boolean sameRegistry(MethodCallExpr filter, Expression registry) {
        return filter.getScope().filter(Expression::isMethodCallExpr).map(Expression::asMethodCallExpr)
                .filter(call -> Evidence.named(call, "config")).flatMap(MethodCallExpr::getScope)
                .filter(scope -> Evidence.same(LocalTypes.initialExpression(scope), LocalTypes.initialExpression(registry)))
                .isPresent();
    }

    private static boolean limits(Expression input, String key, Expression name) {
        Expression value = LocalTypes.initialExpression(input);
        if (!(value instanceof MethodCallExpr call)
                || call.getScope().filter(scope -> MetricTypes.owner(scope, "config.MeterFilter")).isEmpty()) {
            return false;
        }
        if (key != null && Evidence.named(call, "ignoreTags")) {
            return call.getArguments().stream().map(MetricTypes::literal).anyMatch(key::equals);
        }
        if (Evidence.named(call, "maximumAllowableMetrics") && call.getArguments().size() == 1) {
            return true;
        }
        if (key == null || !Evidence.named(call, "maximumAllowableTags") || call.getArguments().size() != 4) {
            return false;
        }
        String meter = MetricTypes.literal(name);
        String prefix = MetricTypes.literal(call.getArgument(0));
        Expression overflow = LocalTypes.initialExpression(call.getArgument(3));
        return prefix != null && (prefix.isEmpty() || meter != null && meter.startsWith(prefix))
                && key.equals(MetricTypes.literal(call.getArgument(1)))
                && overflow instanceof MethodCallExpr policy && Evidence.named(policy, "deny")
                && policy.getArguments().isEmpty()
                && policy.getScope().filter(scope -> MetricTypes.owner(scope, "config.MeterFilter")).isPresent();
    }
}
