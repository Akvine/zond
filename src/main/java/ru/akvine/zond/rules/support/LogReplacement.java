package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.regex.Pattern;

/** Один шаг замены. Отличает ввод для Matcher от текста шаблона и от строки подстановки. */
public record LogReplacement(Expression input, Expression replacement, int removed, int added) {
    private static final String PATTERN = "java.util.regex.Pattern";
    private static final String MATCHER = "java.util.regex.Matcher";

    public static LogReplacement of(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return null;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        if (LoggedText.replacement(call) && LoggedText.string(scope)) {
            boolean regex = call.getNameAsString().equals("replaceAll");
            Expression target = call.getArgument(0);
            return step(scope, call.getArgument(1), regex, removed(target, regex));
        }
        if (!matcherReplacement(call)) {
            return null;
        }
        Expression receiver = LocalTypes.initialExpression(scope);
        if (!(receiver instanceof MethodCallExpr matcher) || !matcher.getNameAsString().equals("matcher")
                || matcher.getArguments().size() != 1 || matcher.getScope().isEmpty()) {
            return null;
        }
        MethodCallExpr compile = compile(matcher.getScope().get());
        if (compile == null && !LocalTypes.typeOf(matcher.getScope().get()).filter("Pattern"::equals).isPresent()) {
            return null;
        }
        // После передачи Matcher другому коду тот мог заменить шаблон через usePattern.
        int removed = compile != null && call.getNameAsString().equals("replaceAll")
                && LocalTypes.isolatedInitializer(matcher, scope) ? compiledMask(compile) : 0;
        return step(matcher.getArgument(0), call.getArgument(0), true, removed);
    }

    public static boolean matcherReplacement(MethodCallExpr call) {
        return call.getArguments().size() == 1
                && (call.getNameAsString().equals("replaceAll") || call.getNameAsString().equals("replaceFirst"));
    }

    public static LogReplacement step(Expression input, Expression value, boolean regex, int removed) {
        Expression target = LocalTypes.initialExpression(value);
        if (target instanceof LambdaExpr lambda) {
            target = lambda.getExpressionBody().orElse(target);
        }
        if (regex && target instanceof MethodCallExpr quote && quote.getNameAsString().equals("quoteReplacement")
                && quote.getArguments().size() == 1 && MethodCalls.isStaticCallOn(quote, MATCHER)) {
            target = quote.getArgument(0);
            regex = false;
        }
        String text = LoggedText.text(target);
        // Группы захвата могут вернуть в результат исходный разделитель.
        int added = text == null || regex && text.indexOf('$') >= 0
                ? LineBreakPattern.BOTH : LineBreakPattern.present(text);
        return new LogReplacement(Nodes.unwrap(input), target, removed, added);
    }

    public static int removed(Expression value, boolean regex) {
        Expression target = LocalTypes.initialExpression(value);
        if (regex && target instanceof MethodCallExpr quote && quote.getNameAsString().equals("quote")
                && quote.getArguments().size() == 1 && MethodCalls.isStaticCallOn(quote, PATTERN)) {
            target = quote.getArgument(0);
            regex = false;
        }
        String pattern = LoggedText.text(target);
        if (pattern == null) {
            return 0;
        }
        return regex ? LineBreakPattern.removedBy(pattern) : LineBreakPattern.literal(pattern);
    }

    public static MethodCallExpr compile(Expression value) {
        Expression source = LocalTypes.initialExpression(value);
        if (LocalTypes.findDeclaration(source).orElse(null) instanceof VariableDeclarator variable
                && variable.getParentNode().filter(node -> node instanceof FieldDeclaration field
                && field.isFinal()).isPresent()) {
            source = variable.getInitializer().map(Nodes::unwrap).orElse(source);
        }
        if (source instanceof MethodCallExpr compile && compile.getNameAsString().equals("compile")
                && !compile.getArguments().isEmpty() && compile.getArguments().size() <= 2
                && MethodCalls.isStaticCallOn(compile, PATTERN)) {
            return compile;
        }
        return null;
    }

    public static int compiledMask(MethodCallExpr compile) {
        int flags = PatternFlags.read(compile).orElse(-1);
        if (!PatternFlags.valid(flags) || (flags & (Pattern.COMMENTS | Pattern.CANON_EQ)) != 0) {
            return 0;
        }
        return removed(compile.getArgument(0), (flags & Pattern.LITERAL) == 0);
    }
}
