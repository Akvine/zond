package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.FullMatchChecks;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

/** В String.split шаблон передают аргументом, в Pattern.split аргумент — входной текст. */
public record SplitOperation(MethodCallExpr call, Expression text, SplitDelimiter delimiter,
                             Long limit, boolean includeDelimiters, boolean compiled) {
    private static final String PATTERN = "java.util.regex.Pattern";
    private static final String STRING = "java.lang.String";

    public static SplitOperation of(MethodCallExpr call) {
        boolean include = call.getNameAsString().equals("splitWithDelimiters");
        int size = call.getArguments().size();
        if (call.getScope().isEmpty() || size != 2 && (size != 1 || include)
                || !include && !call.getNameAsString().equals("split") || Types.isDeclaredInProject(call)) {
            return null;
        }
        Expression scope = Nodes.unwrap(call.getScope().orElseThrow());
        Long limit = size == 1 ? Long.valueOf(0) : ConstantOperations.number(call.getArgument(1));
        Expression first = Nodes.unwrap(call.getArgument(0));
        Expression factory = patternSource(scope);
        if (factory instanceof MethodCallExpr compile && compile.getNameAsString().equals("compile")
                && !compile.getArguments().isEmpty() && LibrarySymbols.on(compile, PATTERN)) {
            return new SplitOperation(call, first, compiled(compile), limit, include, true);
        }
        String type = LocalTypes.typeOf(scope).orElse("");
        if (type.equals("Pattern") && LibraryTypes.compatible(scope, type, PATTERN)) {
            return new SplitOperation(call, first, null, limit, include, true);
        }
        if (!type.isEmpty() && !type.equals("String") && !type.equals("var") && !type.equals("Object")
                || !LibraryTypes.compatible(scope, "String", STRING)) {
            return null;
        }
        return new SplitOperation(call, scope, SplitDelimiter.of(first), limit, include, false);
    }

    public static Expression patternSource(Expression value) {
        Expression source = LocalTypes.initialExpression(value);
        if (LocalTypes.findDeclaration(source).orElse(null) instanceof VariableDeclarator member
                && member.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isFinal()) {
            return member.getInitializer().map(Nodes::unwrap).orElse(source);
        }
        return source;
    }

    public static SplitDelimiter compiled(MethodCallExpr call) {
        if (call.getArguments().size() == 1) {
            return SplitDelimiter.of(call.getArgument(0));
        }
        Expression flags = call.getArgument(1);
        if (LibrarySymbols.constantOwner(flags, PATTERN)) {
            if (LibrarySymbols.constantName(flags).equals("LITERAL")) {
                return SplitDelimiter.literal(call.getArgument(0));
            }
            if (LibrarySymbols.constantName(flags).equals("UNICODE_CHARACTER_CLASS")) {
                return SplitDelimiter.of(call.getArgument(0));
            }
        }
        return null;
    }

    public int exactSize() {
        if (limit == null) {
            return -1;
        }
        if (limit == 1) {
            return 1;
        }
        return delimiter == null ? -1 : FullMatchChecks.string(text)
                .map(value -> delimiter.count(value, limit, includeDelimiters)).orElse(-1);
    }

    public boolean exceedsLimit(long index) {
        return limit != null && limit > 0 && index >= (includeDelimiters ? 2 * limit - 1 : limit);
    }

    public long separators(long index) {
        return includeDelimiters ? (index + 1) / 2 : index;
    }

    public boolean keepsTail(long index) {
        return limit != null && (limit != 0 || includeDelimiters && index % 2 == 1);
    }
}
