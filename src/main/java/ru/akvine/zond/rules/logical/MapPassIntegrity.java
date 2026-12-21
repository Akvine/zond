package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;

import java.util.List;
import java.util.Set;

public final class MapPassIntegrity {
    private static final int MAX_DEPTH = 3;
    private static final Set<String> READS = Set.of("get", "containsKey", "size", "isEmpty");

    private MapPassIntegrity() {
    }

    /** Проверяем видимые передачи DTO во вспомогательные методы. Неизвестный получатель прерывает доказательство. */
    public static boolean onlyReads(Parameter dto, MethodCallExpr accepted) {
        return onlyReads(dto, accepted, MAX_DEPTH);
    }

    private static boolean onlyReads(Parameter dto, MethodCallExpr accepted, int depth) {
        if (depth < 0 || !(dto.getParentNode().orElse(null) instanceof MethodDeclaration method) || method.getBody().isEmpty()) {
            return false;
        }
        for (NameExpr name : references(method, dto)) {
            if (!(name.getParentNode().orElse(null) instanceof MethodCallExpr call)) {
                return false;
            }
            if (call == accepted) {
                continue;
            }
            if (call.getScope().orElse(null) == name) {
                if (!readsProperty(call)) {
                    return false;
                }
            } else {
                int index = call.getArguments().indexOf(name);
                MethodDeclaration target = target(method, call);
                if (index < 0 || target == null || index >= target.getParameters().size()
                        || !onlyReads(target.getParameter(index), null, depth - 1)) {
                    return false;
                }
            }
        }
        return true;
    }

    public static List<NameExpr> references(Node body, Parameter parameter) {
        return body.findAll(NameExpr.class, name -> name.getNameAsString().equals(parameter.getNameAsString())
                && LocalTypes.findDeclaration(name).orElse(null) == parameter);
    }

    private static boolean readsProperty(MethodCallExpr getter) {
        if (MapProperty.read(getter).isEmpty()
                || !(getter.getParentNode().orElse(null) instanceof MethodCallExpr use)
                || use.getScope().orElse(null) != getter) {
            return false;
        }
        return READS.contains(use.getNameAsString()) || use.getNameAsString().equals("values")
                && use.getParentNode().orElse(null) instanceof ForEachStmt loop && loop.getIterable() == use;
    }

    private static MethodDeclaration target(MethodDeclaration caller, MethodCallExpr call) {
        if (call.getScope().isEmpty() || call.getScope().get().isThisExpr()) {
            return caller.findAncestor(ClassOrInterfaceDeclaration.class)
                    .flatMap(type -> MethodCalls.findCallee(call, type)).filter(MethodDeclaration::isPrivate).orElse(null);
        }
        return call.getScope().flatMap(LocalTypes::typeOf)
                .flatMap(name -> ProjectDeclarations.of(call).find(name, call))
                .flatMap(type -> MethodCalls.findCallee(call, type)).orElse(null);
    }

    public static boolean forwardsPut(MethodCallExpr call, MapProperty property) {
        MethodDeclaration method = MethodCalls.findCallee(call, property.owner()).orElse(null);
        if (method == null || method.getParameters().size() != 2 || method.getBody().isEmpty()) {
            return false;
        }
        List<Statement> statements = method.getBody().get().getStatements();
        return statements.size() == 1 && statements.getFirst().isExpressionStmt()
                && statements.getFirst().asExpressionStmt().getExpression() instanceof MethodCallExpr put
                && put.getNameAsString().equals("put") && put.getArguments().size() == 2
                && put.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == property.field()
                && LocalTypes.findDeclaration(put.getArgument(0)).orElse(null) == method.getParameter(0)
                && LocalTypes.findDeclaration(put.getArgument(1)).orElse(null) == method.getParameter(1);
    }
}
