package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.Set;

/** Реальные реализации JDK. Сам интерфейс Queue не запрещает принимать null. */
public final class QueueTypes {
    private static final Set<String> BASIC = Set.of("ArrayDeque", "LinkedList", "PriorityQueue", "Stack");
    private static final Set<String> CONCURRENT = Set.of(
            "ArrayBlockingQueue", "LinkedBlockingQueue", "LinkedBlockingDeque", "ConcurrentLinkedQueue",
            "ConcurrentLinkedDeque", "PriorityBlockingQueue", "LinkedTransferQueue");
    private static final Set<String> BOUNDED = Set.of(
            "ArrayBlockingQueue", "LinkedBlockingQueue", "LinkedBlockingDeque");
    private static final Set<String> INSERT = Set.of(
            "add", "addFirst", "addLast", "offer", "offerFirst", "offerLast",
            "push", "put", "putFirst", "putLast", "transfer", "tryTransfer");

    private QueueTypes() {
    }

    public static String implementation(ObjectCreationExpr creation) {
        String name = creation.getType().getNameAsString();
        String owner = qualified(name);
        return owner != null && creation.getAnonymousClassBody().isEmpty()
                && LibraryTypes.isType(creation.getType(), owner) ? name : "";
    }

    public static boolean rejectsNull(Expression scope) {
        Expression source = LocalTypes.initialExpression(scope);
        if (source instanceof ObjectCreationExpr creation) {
            String name = implementation(creation);
            return !name.isEmpty() && rejectsNull(name);
        }
        String name = LocalTypes.typeOf(scope).orElse("");
        String owner = qualified(name);
        return owner != null && rejectsNull(name) && LibraryTypes.isType(scope, owner);
    }

    public static boolean rejectsNull(String name) {
        return !name.equals("LinkedList") && !name.equals("Stack");
    }

    public static boolean priority(String name) {
        return name.equals("PriorityQueue") || name.equals("PriorityBlockingQueue");
    }

    public static boolean bounded(String name) {
        return BOUNDED.contains(name);
    }

    public static boolean inserts(String operation) {
        return INSERT.contains(operation);
    }

    private static String qualified(String name) {
        if (BASIC.contains(name)) {
            return "java.util." + name;
        }
        return CONCURRENT.contains(name) ? "java.util.concurrent." + name : null;
    }
}
