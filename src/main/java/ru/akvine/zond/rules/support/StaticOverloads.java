package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistMethodDeclaration;
import ru.akvine.zond.loaders.StaticMemberImports;

import java.util.HashMap;
import java.util.Map;

/**
 * Повторный выбор статической перегрузки для тех же типов аргументов в том же классе.
 * Кеширует объявление из JAR. Вывод типа результата с учётом места вызова выполняется отдельно.
 * Доступ из Types под общей блокировкой решателя.
 */
public final class StaticOverloads {
    private static final DataKey<StaticOverloads> KEY = new DataKey<>() {};
    private static final int CAPACITY = 128;

    private final TypeDeclaration<?> owner;
    private final JavaSymbolSolver solver;
    private final Map<String, Map<String, ResolvedMethodDeclaration>> methods = new HashMap<>();
    private int size;

    public StaticOverloads(TypeDeclaration<?> owner, JavaSymbolSolver solver) {
        this.owner = owner;
        this.solver = solver;
    }

    public static boolean eligible(MethodCallExpr call) {
        return call.getScope().isEmpty() && call.getTypeArguments().isEmpty() && call.getArguments().size() <= 2;
    }

    public static TypeDeclaration<?> owner(MethodCallExpr call) {
        for (Node node = call; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof ObjectCreationExpr object && object.getAnonymousClassBody().isPresent()
                    || node instanceof EnumConstantDeclaration) {
                return null;
            }
            if (node instanceof TypeDeclaration<?> type) {
                return type;
            }
        }
        return null;
    }

    public static ResolvedMethodDeclaration lookup(MethodCallExpr call) {
        if (!eligible(call)) {
            return null;
        }
        TypeDeclaration<?> type = owner(call);
        if (type == null || !type.getName().containsData(KEY)) {
            return null;
        }
        StaticOverloads index = type.getName().getData(KEY);
        Map<String, ResolvedMethodDeclaration> overloads = index.methods.get(call.getNameAsString());
        if (overloads == null || type != index.owner || !index.active()) {
            return null;
        }
        String arguments = CallParameterTypes.of(call);
        return arguments == null ? null : overloads.get(arguments);
    }

    public boolean active() {
        return owner.findCompilationUnit().flatMap(unit -> unit.findData(Node.SYMBOL_RESOLVER_KEY))
                .filter(current -> current == solver).isPresent();
    }

    public static void remember(MethodCallExpr call, ResolvedMethodDeclaration result) {
        if (!eligible(call) || !(result instanceof JavassistMethodDeclaration target)) {
            return;
        }
        try {
            if (!target.isStatic() || !StaticMemberImports.matches(call, target.declaringType().getQualifiedName())) {
                return;
            }
            StaticOverloads index = forOwner(call);
            if (index == null || index.size >= CAPACITY) {
                return;
            }
            String signature = CallParameterTypes.of(call);
            if (signature == null) {
                return;
            }
            Map<String, ResolvedMethodDeclaration> overloads = index.methods.computeIfAbsent(
                    call.getNameAsString(), ignored -> new HashMap<>());
            if (overloads.putIfAbsent(signature, result) == null) {
                index.size++;
            }
        } catch (RuntimeException | StackOverflowError ignored) {
            // Отсутствие типа аргумента в classpath не отменяет уже найденное объявление.
        }
    }

    public static StaticOverloads forOwner(MethodCallExpr call) {
        TypeDeclaration<?> type = owner(call);
        CompilationUnit unit = call.findCompilationUnit().orElse(null);
        if (type == null || unit == null
                || !(unit.findData(Node.SYMBOL_RESOLVER_KEY).orElse(null) instanceof JavaSymbolSolver solver)
                || solver.getClass() != JavaSymbolSolver.class) {
            return null;
        }
        StaticOverloads index = type.getName().findData(KEY).orElse(null);
        if (index == null || index.owner != type || index.solver != solver) {
            index = new StaticOverloads(type, solver);
            type.getName().setData(KEY, index);
        }
        return index;
    }
}
