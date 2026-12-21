package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.RegexFacts;

import java.util.List;
import java.util.Optional;

/** Подсказка о валидации формата на пути к парсеру, когда значение затем читается повторно. */
public final class SplitValidationBranches {
    private static final int MAX_CALLS = 3;

    private SplitValidationBranches() {
    }

    public static boolean validated(MethodCallExpr split, long index) {
        if (split.getArguments().size() != 1 || split.getScope().isEmpty()) {
            return false;
        }
        Character delimiter = SplitChecks.string(split.getArgument(0)).map(SplitChecks::separator).orElse(null);
        return delimiter != null && previous(split, split.getScope().get(), delimiter, index, MAX_CALLS);
    }

    private static boolean previous(MethodCallExpr site, Expression value, char delimiter, long index, int depth) {
        if (depth <= 0 || !(Nodes.enclosingCallable(site).orElse(null) instanceof MethodDeclaration method)
                || !method.isPrivate() || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
            return false;
        }
        Parameter data = origin(value, method, 8);
        if (data == null || owner.getMethodsByName(method.getNameAsString()).size() != 1) {
            return false;
        }
        List<MethodCallExpr> callers = owner.findAll(MethodCallExpr.class, call ->
                call.getNameAsString().equals(method.getNameAsString())
                        && call.getScope().map(Expression::isThisExpr).orElse(true));
        int position = method.getParameters().indexOf(data);
        if (callers.size() != 1 || position < 0 || callers.getFirst().getArguments().size() != method.getParameters().size()) {
            return false;
        }
        MethodCallExpr call = callers.getFirst();
        Expression input = call.getArgument(position);
        SwitchEntry branch = site.findAncestor(SwitchEntry.class).orElse(null);
        if (branch == null) {
            return previous(call, input, delimiter, index, depth - 1);
        }
        if (branch.getLabels().size() != 1 || !(branch.getParentNode().orElse(null) instanceof SwitchStmt choice)
                || !(LocalTypes.findDeclaration(choice.getSelector()).orElse(null) instanceof Parameter selector)) {
            return false;
        }
        int mode = method.getParameters().indexOf(selector);
        Node argument = LocalTypes.findDeclaration(input).orElse(null);
        Node selected = mode < 0 ? null : LocalTypes.findDeclaration(call.getArgument(mode)).orElse(null);
        if (selected == null || argument == null || selected == argument) {
            return false;
        }
        return Guards.isProven(call, (test, truth) -> truth && test instanceof MethodCallExpr check
                && validator(check, owner, argument, selected, branch.getLabels().get(0), delimiter, index), ignored -> false);
    }

    private static Parameter origin(Expression input, MethodDeclaration method, int depth) {
        if (depth <= 0) {
            return null;
        }
        Expression current = Nodes.unwrap(input);
        if (current.isArrayAccessExpr()) {
            return origin(current.asArrayAccessExpr().getName(), method, depth - 1);
        }
        if (current instanceof MethodCallExpr call && call.getScope().isPresent()
                && (call.getNameAsString().equals("split") || call.getNameAsString().equals("getValue")
                || call.getNameAsString().equals("toString"))) {
            return origin(call.getScope().get(), method, depth - 1);
        }
        Node declared = LocalTypes.findDeclaration(current).orElse(null);
        if (declared instanceof VariableDeclarator local && local.getInitializer().isPresent()) {
            return origin(local.getInitializer().get(), method, depth - 1);
        }
        return declared instanceof Parameter parameter && parameter.getParentNode().orElse(null) == method ? parameter : null;
    }

    private static boolean validator(MethodCallExpr check, ClassOrInterfaceDeclaration owner, Node data, Node selected,
                                     Expression label, char delimiter, long index) {
        MethodDeclaration method = MethodCalls.findCallee(check, owner).orElse(null);
        if (method == null || method.getParameters().size() != check.getArguments().size()) {
            return false;
        }
        Parameter input = parameter(method, check, data);
        Parameter mode = parameter(method, check, selected);
        if (input == null || mode == null) {
            return false;
        }
        for (SwitchStmt choice : method.findAll(SwitchStmt.class)) {
            if (LocalTypes.findDeclaration(choice.getSelector()).orElse(null) != mode) {
                continue;
            }
            for (SwitchEntry entry : choice.getEntries()) {
                if (entry.getLabels().contains(label) && entry.findFirst(IfStmt.class, branch ->
                        branch.getThenStmt().findFirst(ReturnStmt.class, statement -> statement.getExpression()
                                .filter(value -> value.isBooleanLiteralExpr() && !value.asBooleanLiteralExpr().getValue())
                                .isPresent()).isPresent()
                                && Guards.implies(branch.getCondition(), false, (test, truth) -> truth
                                && test instanceof MethodCallExpr call && matches(call, input, delimiter, index))).isPresent()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Parameter parameter(MethodDeclaration method, MethodCallExpr call, Node actual) {
        for (int i = 0; i < call.getArguments().size(); i++) {
            if (LocalTypes.findDeclaration(call.getArgument(i)).orElse(null) == actual) {
                return method.getParameter(i);
            }
        }
        return null;
    }

    private static boolean matches(MethodCallExpr call, Parameter input, char delimiter, long index) {
        if (!(call.getNameAsString().equals("matches") || call.getNameAsString().equals("find"))
                || !(call.getScope().orElse(null) instanceof MethodCallExpr matcher)
                || !matcher.getNameAsString().equals("matcher") || matcher.getArguments().size() != 1
                || matcher.getArgument(0).findFirst(NameExpr.class, value ->
                LocalTypes.findDeclaration(value).orElse(null) == input).isEmpty()) {
            return false;
        }
        Optional<String> pattern = matcher.getScope().flatMap(SplitChecks::pattern);
        return pattern.filter(regex -> call.getNameAsString().equals("matches")
                        || regex.startsWith("^") && regex.endsWith("$"))
                .flatMap(regex -> RegexFacts.analyze(regex, delimiter)).filter(facts -> facts.retained() >= index).isPresent();
    }
}
