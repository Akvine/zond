package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.resolution.UnsolvedSymbolException;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;

/**
 * JavaParser сохраняет успешный вывод типа на узле, но при неизвестном получателе
 * заново обходит весь префикс цепочки для каждого последующего вызова.
 * Проверяем один раз от начала цепочки к концу. Состояние живёт в том же дереве.
 * Доступ только под блокировкой Types.
 */
public final class MethodReceivers {
    private static final DataKey<Boolean> SOLVED = new DataKey<>() {
    };

    private MethodReceivers() {
    }

    public static boolean unresolved(MethodCallExpr call) {
        if (generatedAccessor(call)) {
            return true;
        }
        if (!(call.getScope().orElse(null) instanceof MethodCallExpr receiver)) {
            return false;
        }
        if (receiver.containsData(SOLVED)) {
            return !receiver.getData(SOLVED);
        }
        if (!standardResolver(receiver)) {
            return false;
        }

        // Исключения самого решателя не доказывают, что тип недоступен.
        try {
            return blockedByReceiver(receiver);
        } catch (RuntimeException | StackOverflowError ignored) {
            return false;
        }
    }

    /** Проверка типа результата не отменяет отдельное разрешение объявления через call.resolve(). */
    public static boolean resultUnavailable(MethodCallExpr call) {
        return call.containsData(SOLVED) ? !call.getData(SOLVED) : unresolved(call);
    }

    /** Если сначала спросили тип начала цепочки, учитываем его при разрешении следующих звеньев. */
    public static ResolvedType calculate(MethodCallExpr call) {
        boolean receiver = call.getParentNode().orElse(null) instanceof MethodCallExpr parent
                && parent.getScope().orElse(null) == call && !call.containsData(SOLVED) && standardResolver(call);
        try {
            ResolvedType type = StaticOverloads.result(call);
            if (receiver) {
                call.setData(SOLVED, true);
            }
            return type;
        } catch (UnsolvedSymbolException unresolved) {
            if (receiver) {
                call.setData(SOLVED, false);
            }
            throw unresolved;
        }
    }

    private static boolean blockedByReceiver(MethodCallExpr receiver) {
        MethodCallExpr first = receiver;
        while (first.getScope().orElse(null) instanceof MethodCallExpr prior && !prior.containsData(SOLVED)) {
            first = prior;
        }
        boolean solved = !(first.getScope().orElse(null) instanceof MethodCallExpr prior) || prior.getData(SOLVED);
        MethodCallExpr current = first;
        while (true) {
            solved = solved && resolveType(current);
            current.setData(SOLVED, solved);
            if (current == receiver) {
                return !solved;
            }
            if (!(current.getParentNode().orElse(null) instanceof MethodCallExpr next)
                    || next.getScope().orElse(null) != current) {
                return false;
            }
            current = next;
        }
    }

    private static boolean resolveType(MethodCallExpr current) {
        if (generatedAccessor(current)) {
            return false;
        }
        try {
            StaticOverloads.result(current);
            return true;
        } catch (UnsolvedSymbolException unresolved) {
            return false;
        }
    }

    /** В исходном дереве отсутствует сгенерированный Lombok метод. Обычный поиск бросает исключение на каждом вызове. */
    public static boolean generatedAccessor(MethodCallExpr call) {
        String name = call.getNameAsString();
        int count = call.getArguments().size();
        if (call.getScope().isEmpty() || call.getTypeArguments().isPresent() || !accessorName(name, count)) {
            return false;
        }
        Expression receiver = Nodes.unwrap(call.getScope().get());
        if (!receiver.isNameExpr() && !receiver.isFieldAccessExpr()
                && !(receiver instanceof ObjectCreationExpr object && object.getAnonymousClassBody().isEmpty())) {
            return false;
        }
        if (!standardResolver(call)) {
            return false;
        }
        // Явное объявление, включая наследуемый метод или перегрузку, требует обычного разрешения.
        TypeDeclaration<?> source = Types.projectType(receiver).orElse(null);
        if (!(source instanceof ClassOrInterfaceDeclaration owner) || owner.isInterface()
                || !owner.getExtendedTypes().isEmpty() || !owner.getImplementedTypes().isEmpty()
                || !DeclaredMembers.of(owner).methods(name).isEmpty()) {
            return false;
        }
        LombokAccessors accessors = LombokAccessors.of(owner);
        return count == 0 ? accessors.getter(name).isPresent() : accessors.writtenField(name).isPresent();
    }

    public static boolean accessorName(String name, int count) {
        return switch (count) {
            case 0 -> name.startsWith("is") || name.startsWith("get") && !name.equals("getClass");
            case 1 -> name.startsWith("set");
            default -> false;
        };
    }

    public static boolean standardResolver(MethodCallExpr receiver) {
        return receiver.findCompilationUnit()
                .flatMap(unit -> unit.findData(Node.SYMBOL_RESOLVER_KEY))
                .filter(solver -> solver.getClass() == JavaSymbolSolver.class)
                .isPresent();
    }
}
