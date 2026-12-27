package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;
import java.util.regex.Pattern;

/** Проверка должна относиться к тому же аргументу и выполняться до использования на каждом пути. */
public final class RequestValueValidation {
    private static final Pattern VALIDATION = Pattern.compile("(?i)^(isValid|valid|verif|check|assert|ensure|require).*");
    private static final Pattern VALIDATOR = Pattern.compile("(?i).*(validator|verifier|checker)$");
    private static final Pattern PRESENCE = Pattern.compile(
            "(?i)^(require|check|verify|validate|assert|ensure|is)?(nonNull|notNull|notEmpty|notBlank|hasText)(Else|ElseGet)?$");

    private RequestValueValidation() {
    }

    public static boolean checked(MethodCallExpr site, RequestInputs roots, CallGraph graph) {
        return !roots.values().isEmpty() && Guards.isProven(site, (expression, truth) ->
                        truth && expression instanceof MethodCallExpr call && validates(call, roots, site, graph, true),
                call -> validates(call, roots, site, graph, false));
    }

    private static boolean validates(MethodCallExpr call, RequestInputs roots, MethodCallExpr site,
                                     CallGraph graph, boolean tested) {
        // Для EnumUtils нужно ещё совпадение типа перечисления, его проверяет RequestEnumGuards.
        if ("isValidEnum".equals(call.getNameAsString()) || PRESENCE.matcher(call.getNameAsString()).matches()) {
            return false;
        }
        boolean validator = VALIDATION.matcher(call.getNameAsString()).matches()
                || call.getScope().filter(scope -> VALIDATOR.matcher(MethodCalls.receiverName(scope)).matches()).isPresent();
        if (!validator) {
            return false;
        }
        Set<String> arguments = roots.matchingArguments(call, graph);
        if (arguments.isEmpty() || changedBetween(call, site, arguments)) {
            return false;
        }
        for (MethodDeclaration target : graph.targetsOf(call)) {
            // Отдельная строка checkCode(raw) игнорирует логический результат проверки.
            if (!tested && Set.of("boolean", "Boolean").contains(LocalTypes.typeName(target.getType()))) {
                return false;
            }
            if (target.getBody().filter(body -> body.getStatements().isEmpty() || body.getStatements().size() == 1
                    && body.getStatement(0).toExpressionStmt().flatMap(line -> line.getExpression().toMethodCallExpr())
                    .filter(operation -> PRESENCE.matcher(operation.getNameAsString()).matches()).isPresent()).isPresent()) {
                return false;
            }
        }
        return tested || !call.getNameAsString().startsWith("isValid");
    }

    private static boolean changedBetween(MethodCallExpr check, MethodCallExpr site, Set<String> arguments) {
        return Nodes.enclosingCallable(site).stream().flatMap(owner -> owner.findAll(AssignExpr.class).stream())
                .anyMatch(write -> write.getTarget().toNameExpr().map(NameExpr::getNameAsString)
                        .filter(arguments::contains).isPresent()
                        && write.getBegin().filter(position -> check.getEnd().filter(position::isAfter).isPresent()
                        && site.getBegin().filter(position::isBefore).isPresent()).isPresent()
                        && !Branches.areExclusive(write, site));
    }
}
