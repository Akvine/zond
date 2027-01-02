package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Proof;

import java.util.Optional;
import java.util.function.Function;

/** Первая буква и домен не раскрывают полный почтовый адрес, только если часть имени действительно потеряна. */
public final class EmailRedaction {
    private EmailRedaction() {
    }

    public static Optional<PrivateValue> result(BinaryExpr sum, Function<Expression, PrivateValue> evaluate) {
        if (!(Nodes.unwrap(sum.getRight()) instanceof MethodCallExpr tail)
                || !tail.getNameAsString().equals("substring") || tail.getArguments().size() != 1
                || tail.getScope().isEmpty() || !(Nodes.unwrap(sum.getLeft()) instanceof BinaryExpr head)
                || head.getOperator() != BinaryExpr.Operator.PLUS || !mask(head.getRight())
                || !(Nodes.unwrap(head.getLeft()) instanceof MethodCallExpr first)) {
            return Optional.empty();
        }
        Expression source = tail.getScope().orElseThrow();
        if (!firstLetter(first) || first.getScope().isEmpty()
                || !TextDisclosure.same(first.getScope().get(), source)
                || LocalTypes.typeOf(source).filter("String"::equals).isEmpty()
                || !(LocalTypes.findDeclaration(tail.getArgument(0)).orElse(null) instanceof VariableDeclarator split)
                || ConstantValues.isReassigned(split) || !separator(split, source)) {
            return Optional.empty();
        }
        PrivateValue input = evaluate.apply(source);
        Proof contact = input.personal();
        if (input.secret() != null || contact == null || !contact.category().equals(PersonalData.Category.EMAIL.label())) {
            return Optional.empty();
        }
        if (hidesAtLeastOneLetter(sum, split)) {
            return Optional.of(PrivateValue.SAFE);
        }
        Proof partial = new Proof(contact.category(), PrivateValue.Origin.SHORT_EMAIL, Confidence.SUSPICION,
                false, true, true, contact.path());
        return Optional.of(new PrivateValue(null, partial, false));
    }

    public static boolean mask(Expression value) {
        String mask = LogBindings.text(value).orElse("");
        return mask.length() >= 2 && mask.chars().allMatch(ch -> ch == '*' || ch == '•' || ch == '×');
    }

    public static boolean firstLetter(MethodCallExpr first) {
        if (first.getArguments().isEmpty() || !TextDisclosure.zero(first.getArgument(0))) {
            return false;
        }
        return first.getNameAsString().equals("charAt") && first.getArguments().size() == 1
                || first.getNameAsString().equals("substring") && first.getArguments().size() == 2
                && Long.valueOf(1).equals(ConstantOperations.number(first.getArgument(1)));
    }

    public static boolean separator(VariableDeclarator split, Expression source) {
        if (!(split.getInitializer().orElse(null) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("indexOf") || call.getArguments().size() != 1
                || call.getScope().isEmpty() || !TextDisclosure.same(call.getScope().get(), source)) {
            return false;
        }
        Expression symbol = Nodes.unwrap(call.getArgument(0));
        return symbol.isCharLiteralExpr() && symbol.asCharLiteralExpr().asChar() == '@'
                || symbol.isStringLiteralExpr() && symbol.asStringLiteralExpr().asString().equals("@");
    }

    public static boolean hidesAtLeastOneLetter(Node value, VariableDeclarator split) {
        Statement statement = value.findAncestor(Statement.class).orElse(null);
        if (statement == null || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        for (Statement earlier : block.getStatements()) {
            if (earlier == statement) {
                break;
            }
            if (earlier instanceof IfStmt guard && exits(guard.getThenStmt()) && excludesShort(guard.getCondition(), split)) {
                return true;
            }
        }
        return false;
    }

    public static boolean exits(Statement statement) {
        if (statement instanceof BlockStmt block) {
            return block.getStatements().getLast().filter(EmailRedaction::exits).isPresent();
        }
        return statement.isReturnStmt() || statement.isThrowStmt();
    }

    public static boolean excludesShort(Expression condition, VariableDeclarator split) {
        if (!(Nodes.unwrap(condition) instanceof BinaryExpr check)) {
            return false;
        }
        if (check.getOperator() == BinaryExpr.Operator.OR) {
            return excludesShort(check.getLeft(), split) || excludesShort(check.getRight(), split);
        }
        Long limit = ConstantOperations.number(check.getRight());
        if (limit == null || LocalTypes.findDeclaration(check.getLeft()).orElse(null) != split) {
            return false;
        }
        return check.getOperator() == BinaryExpr.Operator.LESS && limit >= 2
                || check.getOperator() == BinaryExpr.Operator.LESS_EQUALS && limit >= 1;
    }
}
