package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CallerGuards;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.NonEmptyLists;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Перенос нижней границы размера требует доказательства во всех вызывающих методах. */
public final class NonEmptyInputs {
    private final List<SourceFile> sources;
    private final Map<Parameter, Boolean> parameters = new IdentityHashMap<>();
    private CallerGuards guards;

    public NonEmptyInputs(List<SourceFile> sources) {
        this.sources = sources;
    }

    public boolean proven(Expression collection, MethodCallExpr size) {
        if (!(LocalTypes.findDeclaration(collection).orElse(null) instanceof Parameter parameter)
                || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || !method.isPrivate() || method.getBody().isEmpty() || parameter.isVarArgs()
                || ConstantValues.isReassigned(parameter) || Nodes.isInNestedScope(size, method)) {
            return false;
        }
        return parameters.computeIfAbsent(parameter, input -> atEveryCall(method, input));
    }

    public boolean atEveryCall(MethodDeclaration method, Parameter parameter) {
        if (guards == null) {
            guards = new CallerGuards(sources);
        }
        List<CallGraph.Invocation> callers = guards.callsTo(method);
        if (callers.isEmpty()) {
            return false;
        }
        int index = method.getParameters().indexOf(parameter);
        boolean readOnly = NonEmptyLists.readOnly(method.getBody().orElseThrow(), parameter);
        for (CallGraph.Invocation invocation : callers) {
            MethodCallExpr site = invocation.site();
            if (index < 0 || index >= site.getArguments().size() || !verified(site, index, readOnly)) {
                return false;
            }
        }
        return true;
    }

    public static boolean verified(MethodCallExpr site, int index, boolean readOnly) {
        Expression value = Nodes.unwrap(site.getArgument(index));
        if (!value.isNameExpr()) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        if (declared == null || ConstantValues.isReassigned(declared)) {
            return false;
        }
        ListIdentity identity = ListIdentity.of(value);
        if (identity == null || !FirstElementGuard.proven(value, site, false)) {
            return false;
        }
        if (identity.fixed()) {
            return true;
        }
        // Другой аргумент может передать тот же список под другим именем или изменить его до входа в метод.
        if (!readOnly) {
            return false;
        }
        for (int i = 0; i < site.getArguments().size(); i++) {
            if (i != index && site.getArgument(i).findFirst(Expression.class, argument ->
                    (argument.isNameExpr() || argument.isFieldAccessExpr()) && identity.related(argument)).isPresent()) {
                return false;
            }
        }
        return true;
    }
}
