package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Статические импорты Mockito, источники тестовых двойников и захват аргументов. */
public final class MockitoSymbols {
    private static final String MOCKITO = "org.mockito.Mockito";
    private static final String BDD = "org.mockito.BDDMockito";
    private static final String CAPTOR = "org.mockito.ArgumentCaptor";
    private static final Set<String> SPIES = Set.of("Spy", "SpyBean", "MockitoSpyBean");
    private static final Set<String> MATCHERS = Set.of("any", "anyObject", "anyVararg", "anyString",
            "anyInt", "anyLong", "anyDouble", "anyFloat", "anyShort", "anyByte", "anyChar", "anyBoolean",
            "anyCollection", "anyList", "anyIterable", "anySet", "anyMap", "argThat", "intThat", "longThat",
            "floatThat", "doubleThat", "booleanThat", "charThat", "byteThat", "shortThat", "isA", "isNull",
            "notNull", "isNotNull", "nullable", "eq", "same", "refEq", "contains", "matches", "endsWith",
            "startsWith", "assertArg");
    private static final Set<String> EXTRA = Set.of("or", "and", "not", "aryEq", "cmpEq", "geq", "leq",
            "gt", "lt", "find", "eq");

    private MockitoSymbols() {
    }

    public static boolean api(MethodCallExpr call) {
        return LibrarySymbols.qualified(call, MOCKITO) || LibrarySymbols.qualified(call, BDD);
    }

    public static boolean spy(Expression receiver) {
        Expression initial = LocalTypes.initialExpression(receiver);
        if (initial instanceof MethodCallExpr creation && creation.getNameAsString().equals("spy") && api(creation)) {
            return true;
        }
        Node declared = LocalTypes.aliasRoot(receiver).orElse(null);
        if (declared instanceof Parameter parameter) {
            return Annotations.hasAny(parameter, SPIES);
        }
        if (declared instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            return Annotations.hasAny(field, SPIES) || field.isFinal() && variable.getInitializer().map(Nodes::unwrap)
                    .filter(Expression::isMethodCallExpr).map(Expression::asMethodCallExpr)
                    .filter(call -> call.getNameAsString().equals("spy") && api(call)).isPresent();
        }
        return false;
    }

    public static boolean captor(Expression receiver) {
        if (LibraryTypes.isType(receiver, CAPTOR)) {
            return true;
        }
        Expression initial = LocalTypes.initialExpression(receiver);
        return initial instanceof MethodCallExpr factory && factory.getNameAsString().equals("forClass")
                && LibrarySymbols.qualified(factory, CAPTOR);
    }

    public static boolean matcher(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (name.equals("capture") && call.getScope().filter(MockitoSymbols::captor).isPresent()) {
            return true;
        }
        return MATCHERS.contains(name) && (api(call) || LibrarySymbols.qualified(call, "org.mockito.ArgumentMatchers")
                || LibrarySymbols.qualified(call, "org.mockito.Matchers"))
                || EXTRA.contains(name) && LibrarySymbols.qualified(call, "org.mockito.AdditionalMatchers");
    }
}
