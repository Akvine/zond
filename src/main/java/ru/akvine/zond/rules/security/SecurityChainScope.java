package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** anyRequest относится к выбранной цепочке. Правила requestMatchers внутри неё не ограничивают всю цепочку. */
public final class SecurityChainScope {
    private static final Set<String> CONFIGURATIONS = Set.of("authorizeHttpRequests", "authorizeRequests");
    private static final Set<String> SELECTORS = Set.of("securityMatcher", "securityMatchers", "requestMatcher",
            "antMatcher", "mvcMatcher", "regexMatcher");
    private static final Set<String> PATH_SELECTORS = Set.of("securityMatcher", "antMatcher", "mvcMatcher");

    private SecurityChainScope() {
    }

    public static boolean restricted(MethodCallExpr permit) {
        MethodCallExpr configuration = configurationFor(permit);
        MethodDeclaration owner = permit.findAncestor(MethodDeclaration.class).orElse(null);
        if (configuration == null || owner == null || configuration.getScope().isEmpty()) {
            return false;
        }
        Expression builder = base(configuration);
        Node declaration = LocalTypes.findDeclaration(builder).orElse(null);
        if (declaration == null || ConstantValues.isReassigned(declaration)) {
            return false;
        }
        List<MethodCallExpr> selectors = owner.findAll(MethodCallExpr.class, call ->
                SELECTORS.contains(call.getNameAsString()) && LocalTypes.findDeclaration(base(call)).orElse(null) == declaration);
        if (selectors.size() != 1) {
            return false;
        }
        MethodCallExpr selector = selectors.getFirst();
        return PATH_SELECTORS.contains(selector.getNameAsString()) && !selector.getArguments().isEmpty()
                && selector.getArguments().stream().allMatch(SecurityChainScope::limitedPath)
                && (inChain(configuration, selector) || previousStatement(configuration, selector));
    }

    public static MethodCallExpr configurationFor(MethodCallExpr permit) {
        Expression receiver = base(permit);
        LambdaExpr lambda = permit.findAncestor(LambdaExpr.class).orElse(null);
        if (lambda != null && lambda.getParentNode().orElse(null) instanceof MethodCallExpr config
                && CONFIGURATIONS.contains(config.getNameAsString()) && lambda.getParameters().size() == 1
                && LocalTypes.findDeclaration(receiver).orElse(null) == lambda.getParameter(0)) {
            return config;
        }
        Expression part = permit;
        while (part instanceof MethodCallExpr call && call.getScope().isPresent()) {
            if (CONFIGURATIONS.contains(call.getNameAsString())) {
                return call;
            }
            part = Nodes.unwrap(call.getScope().orElseThrow());
        }
        return null;
    }

    public static Expression base(MethodCallExpr call) {
        Expression item = call;
        while (item instanceof MethodCallExpr part && part.getScope().isPresent()) {
            item = Nodes.unwrap(part.getScope().orElseThrow());
        }
        return item;
    }

    public static boolean inChain(MethodCallExpr start, MethodCallExpr selector) {
        Expression current = start;
        while (current instanceof MethodCallExpr call && call.getScope().isPresent()) {
            current = Nodes.unwrap(call.getScope().orElseThrow());
            if (current == selector) {
                return true;
            }
        }
        return false;
    }

    public static boolean previousStatement(MethodCallExpr start, MethodCallExpr selector) {
        Statement statement = start.findAncestor(Statement.class).orElse(null);
        if (statement == null || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        int index = block.getStatements().indexOf(statement);
        return index > 0 && block.getStatement(index - 1).isExpressionStmt()
                && block.getStatement(index - 1).asExpressionStmt().getExpression() == selector;
    }

    public static boolean limitedPath(Expression pattern) {
        String path = ConstantValues.evaluate(pattern).filter(String.class::isInstance)
                .map(String.class::cast).orElse("");
        return path.equals("/") || path.length() > 1 && path.startsWith("/")
                && Character.isLetterOrDigit(path.charAt(1)) && !path.contains("${");
    }
}
