package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** getValue требует хотя бы один захваченный аргумент. getAllValues до захвата возвращает пустой список. */
public final class MockitoCapture {
    private MockitoCapture() {
    }

    public static boolean missing(MethodCallExpr read) {
        Expression receiver = read.getScope().orElse(null);
        if (receiver == null || !read.getArguments().isEmpty()
                || !(LocalTypes.aliasRoot(receiver).orElse(null) instanceof VariableDeclarator variable)
                || LocalTypes.stableLocal(receiver).isEmpty() || variable.getInitializer().isEmpty()) {
            return false;
        }
        Expression initial = Nodes.unwrap(variable.getInitializer().get());
        if (!(initial instanceof MethodCallExpr create) || !(create.getNameAsString().equals("forClass")
                || create.getNameAsString().equals("captor"))
                || !LibrarySymbols.qualified(create, "org.mockito.ArgumentCaptor")) {
            return false;
        }
        Node scope = Nodes.enclosingCallable(read).orElse(null);
        if (scope == null || read.findAncestor(LambdaExpr.class).orElse(null)
                != variable.findAncestor(LambdaExpr.class).orElse(null)) {
            return false;
        }
        return scope.findFirst(MethodCallExpr.class, call -> earlierUse(call, read, variable, scope)).isEmpty();
    }

    private static boolean earlierUse(MethodCallExpr call, MethodCallExpr read, VariableDeclarator variable, Node scope) {
        if (call.getBegin().isEmpty() || read.getBegin().isEmpty()
                || !call.getBegin().get().isBefore(read.getBegin().get()) || Branches.areExclusive(call, read)) {
            return false;
        }
        boolean captured = call.getNameAsString().equals("capture")
                && call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == variable;
        // Передали объект вспомогательному методу. Без его сводки не доказываем отсутствие захвата.
        boolean escaped = call.getArguments().stream().anyMatch(value -> LocalTypes.aliasRoot(value).orElse(null) == variable);
        return (captured || escaped) && !ConstantValues.isUnreachable(call, scope) && (!captured || !verifiesZero(call));
    }

    private static boolean verifiesZero(MethodCallExpr capture) {
        if (!(capture.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !(call.getScope().orElse(null) instanceof MethodCallExpr verify)) {
            return false;
        }
        MockitoCall invocation;
        int argument;
        if (verify.getNameAsString().equals("verify")) {
            invocation = MockitoCall.parse(verify);
            argument = 1;
        } else if (verify.getNameAsString().equals("should")
                && verify.getScope().orElse(null) instanceof MethodCallExpr then) {
            invocation = MockitoCall.parse(then);
            argument = 0;
        } else {
            return false;
        }
        if (invocation == null || verify.getArguments().size() != argument + 1
                || !(verify.getArgument(argument) instanceof MethodCallExpr mode) || !MockitoSymbols.api(mode)) {
            return false;
        }
        if (mode.getNameAsString().equals("never")) {
            return true;
        }
        if (mode.getArguments().size() != 1
                || !(ConstantValues.evaluate(mode.getArgument(0)).orElse(null) instanceof Number count)) {
            return false;
        }
        return switch (mode.getNameAsString()) {
            case "times" -> count.longValue() == 0;
            case "atMost" -> count.longValue() == 0 || count.longValue() > 0 && unusedMock(invocation.receiver());
            case "atLeast" -> count.longValue() == 0 && unusedMock(invocation.receiver());
            default -> false;
        };
    }

    /** atMost(n) допускает захват. Нулевое число взаимодействий известно лишь до первого чтения свежего mock. */
    private static boolean unusedMock(Expression receiver) {
        VariableDeclarator local = LocalTypes.stableLocal(receiver).orElse(null);
        if (local == null || local.getInitializer().isEmpty() || receiver.getBegin().isEmpty()
                || !(Nodes.unwrap(local.getInitializer().get()) instanceof MethodCallExpr creation)
                || !creation.getNameAsString().equals("mock") || !MockitoSymbols.api(creation)) {
            return false;
        }
        return Nodes.enclosingCallable(receiver).filter(scope -> scope.findFirst(NameExpr.class,
                name -> name.getNameAsString().equals(local.getNameAsString()) && name.getBegin().isPresent()
                        && name.getBegin().get().isBefore(receiver.getBegin().get())
                        && LocalTypes.findDeclaration(name).orElse(null) == local).isEmpty()).isPresent();
    }
}
