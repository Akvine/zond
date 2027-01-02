package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryFragments;
import ru.akvine.zond.rules.support.QueryNumbers;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.SqlLexer;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Модель формы запроса для подсчёта строк. Внешнее значение допустимо только внутри
 * строкового литерала. Подстановка не доказывает безопасность SQL и не попадает в общий кеш.
 */
public final class SingleRowInputs {
    private static final String VALUE = "__zond_quoted_value__";
    private static final Set<String> STRING_TRANSFORMS = Set.of("toLowerCase", "toUpperCase", "trim", "strip");
    private static final int MAX_CALLS = 32;

    private final List<SourceFile> files;
    private final MethodDeclaration owner;
    private final Map<Parameter, QueryFragments> bindings = new IdentityHashMap<>();

    public SingleRowInputs(Expression query, List<SourceFile> files) {
        this.owner = query.findAncestor(MethodDeclaration.class).orElse(null);
        this.files = files;
    }

    public boolean returnsRow(Expression query) {
        QueryFragments choices = new QueryVariants(this::input, new QueryNumbers()).alternatives(query);
        if (!exhaustive(choices)) {
            return false;
        }
        List<String> queries = choices.texts();
        return !queries.isEmpty() && queries.stream().allMatch(sql ->
                (!sql.contains(VALUE) || SqlLexer.onlyInsideStrings(sql, VALUE)) && SingleRowSql.returnsRow(sql));
    }

    private QueryFragments input(Expression expression) {
        Expression value = expression;
        if (value instanceof MethodCallExpr call) {
            if (call.getScope().isEmpty() || !STRING_TRANSFORMS.contains(call.getNameAsString())
                    || !call.getArguments().isEmpty()) {
                return QueryFragments.UNKNOWN;
            }
            value = Nodes.unwrap(call.getScope().get());
        }
        if (!(value instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter parameter)
                || !LocalTypes.typeName(parameter.getType()).equals("String") || parameter.isVarArgs()
                || ConstantValues.isReassigned(parameter)) {
            return QueryFragments.UNKNOWN;
        }
        if (value == expression && owner != null && parameter.getParentNode().orElse(null) == owner) {
            QueryFragments known = bindings.computeIfAbsent(parameter, this::knownArguments);
            if (known.complete()) {
                return known;
            }
        }
        return QueryFragments.text(VALUE);
    }

    private QueryFragments knownArguments(Parameter parameter) {
        if (owner.isPublic() || !owner.getAnnotations().isEmpty() || owner.getParameters().stream().anyMatch(Parameter::isVarArgs)) {
            return QueryFragments.UNKNOWN;
        }
        CompilationUnit unit = owner.findCompilationUnit().orElse(null);
        if (unit == null || !owner.isPrivate() && files.stream().noneMatch(file -> file.unit() == unit && ExecutionSources.test(file))) {
            return QueryFragments.UNKNOWN;
        }
        String name = owner.getNameAsString();
        int slot = owner.getParameters().indexOf(parameter);
        if (slot < 0 || referenced(unit, name)) {
            return QueryFragments.UNKNOWN;
        }
        List<CallGraph.Invocation> calls = CallGraph.unambiguousInvocations(files).uniqueCallsTo(owner);
        if (calls.isEmpty() || calls.size() > MAX_CALLS) {
            return QueryFragments.UNKNOWN;
        }
        QueryFragments result = QueryFragments.UNREACHABLE;
        for (CallGraph.Invocation invocation : calls) {
            MethodCallExpr call = invocation.site();
            if (call.getArguments().size() <= slot) {
                return QueryFragments.UNKNOWN;
            }
            QueryFragments options = new QueryVariants().alternatives(call.getArgument(slot));
            if (!exhaustive(options) || options.texts().isEmpty()) {
                return QueryFragments.UNKNOWN;
            }
            // Условия из разных вызывающих методов независимы.
            for (String text : options.texts()) {
                result = result.union(QueryFragments.text(text));
            }
        }
        return result;
    }

    private boolean referenced(CompilationUnit unit, String name) {
        if (owner.isPrivate()) {
            return unit.findFirst(MethodReferenceExpr.class, ref -> ref.getIdentifier().equals(name)).isPresent();
        }
        return files.stream().flatMap(file -> file.nodesOf(MethodReferenceExpr.class).stream())
                .anyMatch(ref -> ref.getIdentifier().equals(name));
    }

    private static boolean exhaustive(QueryFragments alternatives) {
        return alternatives.complete() && (!alternatives.symbolic() || alternatives.plan().expand().exhaustive());
    }
}
