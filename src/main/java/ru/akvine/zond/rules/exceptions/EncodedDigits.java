package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DecimalSizeChecks;
import ru.akvine.zond.rules.support.FullMatchChecks;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.RegexArguments;
import ru.akvine.zond.rules.support.RegexFacts;
import ru.akvine.zond.rules.support.text.MatchedText;
import ru.akvine.zond.rules.support.text.StringBranches;

/** Проверка цепочки split → преобразование каждого поля → append → разбор результата. */
public record EncodedDigits(Parameter input, Expression rejection, char separator, NumericGroupFormat format) {
    public static NumericText.Result assess(MethodCallExpr parse) {
        if (parse.getArguments().size() != 2
                || !(LocalTypes.initialExpression(parse.getArgument(0)) instanceof MethodCallExpr call)
                || call.getArguments().size() != 1) {
            return NumericText.Result.UNKNOWN;
        }
        NumberParsers.Contract contract = NumberParsers.contract(parse);
        if (contract == null) {
            return NumericText.Result.UNKNOWN;
        }
        MethodDeclaration method = StringBranches.boundMethod(call);
        if (method == null || !LibraryTypes.isType(method.getParameter(0).getType(), "java.lang.String")
                || ConstantValues.isReassigned(method.getParameter(0))) {
            return NumericText.Result.UNKNOWN;
        }
        EncodedDigits encoder = inspect(method, contract.radix());
        if (encoder == null) {
            return NumericText.Result.UNKNOWN;
        }
        int width = NumericPadding.safeWidth(parse, contract.radix());
        Expression actual = call.getArgument(0);
        if (DecimalSizeChecks.provenPattern(actual, call, pattern -> encoder.accepts(pattern, width))) {
            return NumericText.Result.VALID;
        }
        // Формат может быть доказан и тогда, когда число разрядов слишком велико.
        return DecimalSizeChecks.provenPattern(actual, call, pattern -> encoder.accepts(pattern, Integer.MAX_VALUE))
                ? NumericText.Result.MAY_OVERFLOW : NumericText.Result.UNKNOWN;
    }

    /** Разрешены только локальные буферы и ровно одна запись в каждой итерации. */
    public static EncodedDigits inspect(MethodDeclaration method, int radix) {
        BlockStmt body = method.getBody().orElseThrow();
        int count = body.getStatements().size();
        if (count < 4 || count > 5 || !(body.getStatement(0) instanceof IfStmt guard)
                || guard.getElseStmt().isPresent() || !(single(guard.getThenStmt()) instanceof ReturnStmt rejected)
                || rejected.getExpression().map(Nodes::unwrap).filter(Expression::isNullLiteralExpr).isEmpty()
                || !(body.getStatement(count - 2) instanceof ForEachStmt loop)
                || !(body.getStatement(count - 1) instanceof ReturnStmt result)) {
            return null;
        }
        Parameter input = method.getParameter(0);
        Character separator = separator(loop, input, count == 5 ? body.getStatement(1) : null);
        VariableDeclarator builder = declaration(body.getStatement(count - 3));
        if (separator == null || Character.isDigit(separator) || !emptyBuilder(builder)
                || !(result.getExpression().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr text)
                || !receiver(text, builder, "toString", 0)
                || !(single(loop.getBody()) instanceof ExpressionStmt step)
                || !(Nodes.unwrap(step.getExpression()) instanceof MethodCallExpr append)
                || !receiver(append, builder, "append", 1)) {
            return null;
        }
        VariableDeclarator element = loop.getVariable().getVariable(0);
        NumericGroupFormat format = NumericGroupFormat.read(append.getArgument(0), element, radix);
        return format == null ? null : new EncodedDigits(input, guard.getCondition(), separator, format);
    }

    public static Character separator(ForEachStmt loop, Parameter input, Statement assignment) {
        Expression values = Nodes.unwrap(loop.getIterable());
        if (assignment != null) {
            VariableDeclarator array = declaration(assignment);
            if (array == null || LocalTypes.findDeclaration(values).orElse(null) != array) {
                return null;
            }
            values = array.getInitializer().map(Nodes::unwrap).orElse(null);
        }
        if (!(values instanceof MethodCallExpr split) || !receiver(split, input, "split", 1)) {
            return null;
        }
        return FullMatchChecks.string(split.getArgument(0)).map(RegexArguments::separator).orElse(null);
    }

    public static boolean emptyBuilder(VariableDeclarator builder) {
        return builder != null && builder.getInitializer().map(Nodes::unwrap).orElse(null) instanceof ObjectCreationExpr init
                && init.getArguments().isEmpty() && LibraryTypes.isType(init.getType(), "java.lang.StringBuilder");
    }

    public static boolean receiver(MethodCallExpr call, Node variable, String method, int arguments) {
        return call.getNameAsString().equals(method) && call.getArguments().size() == arguments
                && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == variable;
    }

    public static Statement single(Statement statement) {
        return statement instanceof BlockStmt block && block.getStatements().size() == 1
                ? block.getStatement(0) : statement;
    }

    public static VariableDeclarator declaration(Statement statement) {
        if (statement instanceof ExpressionStmt line && line.getExpression() instanceof VariableDeclarationExpr locals
                && locals.getVariables().size() == 1) {
            return locals.getVariable(0);
        }
        return null;
    }

    public boolean accepts(String pattern, int width) {
        return RegexFacts.analyze(pattern, separator).filter(facts -> format.fits(facts, width))
                .filter(facts -> new MatchedText(input, pattern, facts).proves(rejection, false)).isPresent();
    }
}
