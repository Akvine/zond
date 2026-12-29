package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import lombok.experimental.UtilityClass;

import java.util.Optional;
import java.util.Set;

/**
 * Какая коллекция лежит в переменной: по инициализатору (Map<K, V> cache = new ConcurrentHashMap<>())
 * либо по объявленному типу.
 */
@UtilityClass
public class CollectionKinds {
    private static final Set<String> SYNCHRONIZED = Set.of(
            "Vector", "Stack", "Hashtable", "Properties", "StringBuffer", "DelayQueue", "TransferQueue",
            "LinkedTransferQueue", "SynchronousQueue", "PriorityBlockingQueue");
    private static final Set<String> WRAPPERS = Set.of(
            "synchronizedList", "synchronizedCollection", "synchronizedSet", "synchronizedMap",
            "synchronizedSortedSet", "synchronizedSortedMap", "synchronizedNavigableMap", "synchronizedNavigableSet");

    private final static Set<String> CONCURRENT_MAP_TYPES =
            Set.of("ConcurrentHashMap", "ConcurrentMap", "ConcurrentSkipListMap", "ConcurrentNavigableMap");

    public boolean isConcurrentMap(Expression scope) {
        // Объявление не в этом файле (поле другого класса, результат метода) - смотрим на настоящий тип
        if (LocalTypes.findDeclaration(scope).isEmpty()) {
            return Types.hierarchy(scope).stream().anyMatch(CONCURRENT_MAP_TYPES::contains);
        }
        return LocalTypes.findDeclaration(scope)
                .flatMap(CollectionKinds::implementation)
                .filter(CONCURRENT_MAP_TYPES::contains)
                .isPresent();
    }

    /**
     * @return true, если коллекция из выражения рассчитана на работу из нескольких потоков
     */
    public boolean isThreadSafe(Expression scope) {
        if (LocalTypes.findDeclaration(scope).isEmpty()) {
            return Types.hierarchy(scope).stream().anyMatch(CollectionKinds::isThreadSafeType);
        }
        return LocalTypes.findDeclaration(scope).filter(CollectionKinds::isThreadSafeDeclaration).isPresent();
    }

    /**
     * @return true для Concurrent*, CopyOnWrite*, блокирующих очередей и Collections.synchronized*
     */
    public boolean isThreadSafeDeclaration(Node declaration) {
        return initializer(declaration).map(LocalTypes::initialExpression)
                .filter(CollectionKinds::threadSafeFactory).isPresent()
                || implementation(declaration).filter(CollectionKinds::isThreadSafeType).isPresent();
    }

    public boolean threadSafeFactory(Expression value) {
        if (value.isObjectCreationExpr()) {
            return isThreadSafeType(value.asObjectCreationExpr().getType().getNameAsString());
        }
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        String method = call.getNameAsString();
        if (WRAPPERS.contains(method)) {
            return LibrarySymbols.on(call, "java.util.Collections");
        }
        if (method.equals("newKeySet")) {
            return LibrarySymbols.on(call, "java.util.concurrent.ConcurrentHashMap");
        }
        if (method.equals("newSetFromMap") && call.getArguments().size() == 1
                && LibrarySymbols.on(call, "java.util.Collections")) {
            Expression backing = LocalTypes.initialExpression(call.getArgument(0));
            if (backing.isObjectCreationExpr()) {
                return CONCURRENT_MAP_TYPES.contains(backing.asObjectCreationExpr().getType().getNameAsString());
            }
            return isConcurrentMap(backing);
        }
        return false;
    }

    public boolean isThreadSafeType(String type) {
        return SYNCHRONIZED.contains(type) || type.startsWith("Concurrent") || type.startsWith("CopyOnWrite")
                || type.endsWith("BlockingQueue") || type.endsWith("BlockingDeque");
    }

    // Класс из new ...(), а если инициализатора нет - объявленный тип
    public Optional<String> implementation(Node declaration) {
        Optional<String> created = initializer(declaration)
                .filter(Expression::isObjectCreationExpr)
                .map(value -> value.asObjectCreationExpr().getType().getNameAsString());
        return created.or(() -> LocalTypes.declaredType(declaration));
    }

    public Optional<Expression> initializer(Node declaration) {
        return Optional.of(declaration)
                .filter(node -> node instanceof VariableDeclarator)
                .flatMap(node -> ((VariableDeclarator) node).getInitializer())
                .map(Nodes::unwrap);
    }
}
