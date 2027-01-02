package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SimpleName;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;

import java.util.HashMap;
import java.util.Map;

/**
 * Выбор перегрузки для конкретного получателя и типов аргументов в пределах одного класса.
 * Индекс живёт в дереве вызова. Подстановки результата повторно используем только
 * у статического импорта в позиции получателя. Доступ под блокировкой Types.
 */
public final class CallOverloads {
    private static final DataKey<CallOverloads> KEY = new DataKey<>() {};
    private static final int CAPACITY = 256;

    private final TypeDeclaration<?> owner;
    private final JavaSymbolSolver solver;
    private final Map<String, Map<Signature, ResolvedMethodDeclaration>> methods = new HashMap<>();
    private Map<ImportedResult, ResolvedType> results;
    private int size;

    public record ImportedResult(String name, String arguments) {
    }

    /** Пустое имя получателя допустимо только для подтверждённого статического импорта. */
    public record Signature(String receiver, String arguments) {
    }

    public CallOverloads(TypeDeclaration<?> owner, JavaSymbolSolver solver) {
        this.owner = owner;
        this.solver = solver;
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

    public static CallOverloads forOwner(MethodCallExpr call, boolean create) {
        TypeDeclaration<?> type = owner(call);
        if (type == null || !(type.findCompilationUnit().flatMap(unit -> unit.findData(Node.SYMBOL_RESOLVER_KEY))
                .orElse(null) instanceof JavaSymbolSolver solver) || solver.getClass() != JavaSymbolSolver.class) {
            return null;
        }
        SimpleName key = type.getName();
        synchronized (key) {
            CallOverloads index = key.findData(KEY).orElse(null);
            if (index != null && index.owner == type && index.solver == solver) {
                return index;
            }
            if (!create) {
                return null;
            }
            index = new CallOverloads(type, solver);
            key.setData(KEY, index);
            return index;
        }
    }

    public static ResolvedMethodDeclaration select(MethodCallExpr call) {
        Expression receiver = call.getScope().orElse(null);
        if (call.getTypeArguments().isPresent() || call.getArguments().size() > 2
                || receiver != null && !(receiver instanceof NameExpr || receiver instanceof MethodCallExpr)) {
            return call.resolve();
        }
        if (receiver instanceof MethodCallExpr parent && DeclaredResults.known(parent) != null) {
            ResolvedMethodDeclaration projected = ExactOverloads.projected(call, parent);
            return projected != null ? projected : call.resolve();
        }
        CallOverloads index = forOwner(call, false);
        String name = call.getNameAsString();
        Map<Signature, ResolvedMethodDeclaration> overloads = index == null ? null : index.methods.get(name);
        Signature signature = overloads == null ? null : signature(call);
        if (signature != null) {
            ResolvedMethodDeclaration known = overloads.get(signature);
            if (known != null) {
                return known;
            }
        }
        ResolvedMethodDeclaration selected = call.resolve();
        if (overloads == null || signature != null) {
            remember(call, selected, signature);
        }
        return selected;
    }

    public static void remember(MethodCallExpr call, ResolvedMethodDeclaration selected, Signature known) {
        try {
            if (call.getScope().isEmpty() ? !StaticOverloads.imported(call, selected) : selected.isStatic()) {
                return;
            }
            Signature key = known == null ? signature(call) : known;
            if (key == null) {
                return;
            }
            CallOverloads index = forOwner(call, true);
            if (index == null || index.size >= CAPACITY) {
                return;
            }
            Map<Signature, ResolvedMethodDeclaration> methods = index.methods.computeIfAbsent(
                    call.getNameAsString(), ignored -> new HashMap<>(4));
            if (methods.putIfAbsent(key, selected) == null) {
                index.size++;
            }
        } catch (RuntimeException | StackOverflowError ignored) {
            // Отсутствие типа аргумента в classpath не отменяет уже найденное объявление.
        }
    }

    public static Signature signature(MethodCallExpr call) {
        try {
            Expression receiver = call.getScope().orElse(null);
            if (receiver instanceof NameExpr name && LocalTypes.findDeclaration(name).isEmpty()) {
                return null;
            }
            String type = receiver == null ? "" : CallParameterTypes.receiver(receiver);
            if (type == null) {
                return null;
            }
            String arguments = CallParameterTypes.of(call);
            return arguments == null ? null : new Signature(type, arguments);
        } catch (RuntimeException | StackOverflowError unavailable) {
            return null;
        }
    }

    public static ResolvedMethodDeclaration imported(MethodCallExpr call) {
        ImportedMethod resolved = importedMethod(call);
        return resolved == null ? null : resolved.method();
    }

    /** Проверяем тот же класс и тот же решатель даже при клонировании узла JavaParser. */
    public static ImportedMethod importedMethod(MethodCallExpr call) {
        if (call.getScope().isPresent() || call.getTypeArguments().isPresent()) {
            return null;
        }
        CallOverloads index = forOwner(call, false);
        if (index == null) {
            return null;
        }
        String name = call.getNameAsString();
        Map<Signature, ResolvedMethodDeclaration> overloads = index.methods.get(name);
        if (overloads == null) {
            return null;
        }
        String arguments = CallParameterTypes.of(call);
        if (arguments == null) {
            return null;
        }
        ResolvedMethodDeclaration method = overloads.get(new Signature("", arguments));
        return method == null ? null : new ImportedMethod(index, new ImportedResult(name, arguments), method);
    }

    public record ImportedMethod(CallOverloads index, ImportedResult key, ResolvedMethodDeclaration method) {
        /** В позиции получателя тип не зависит от контекста присваивания. */
        public ResolvedType receiverType(MethodCallExpr call) {
            ResolvedType previous = index.results == null ? null : index.results.get(key);
            if (previous != null) {
                return previous;
            }
            ResolvedType resolved = call.calculateResolvedType();
            try {
                // На каждую из максимум CAPACITY сигнатур приходится не более одного результата.
                if (CallParameterTypes.concrete(resolved, 0) != null) {
                    if (index.results == null) {
                        index.results = new HashMap<>();
                    }
                    index.results.put(key, resolved);
                }
            } catch (RuntimeException | StackOverflowError unavailable) {
                // Неполное описание запрещает повторное использование, сам тип уже известен.
            }
            return resolved;
        }
    }
}
