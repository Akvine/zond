package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.resources.StartupRegistrations;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.BeanScopes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.Set;

/** Риск накопления в коллекции, для которой внутри проекта видна вся основная работа с элементами. */
public final class GrowingCollections {
    private static final Set<String> GENERAL = Set.of("ArrayList", "LinkedList", "ArrayDeque", "PriorityQueue",
            "Vector", "Stack");
    private static final Set<String> CONCURRENT = Set.of("CopyOnWriteArrayList", "ConcurrentLinkedQueue",
            "ConcurrentLinkedDeque", "PriorityBlockingQueue", "LinkedTransferQueue", "DelayQueue");
    private static final Set<String> GROW = Set.of("add", "addFirst", "addLast", "addAll", "offer", "offerFirst",
            "offerLast", "push", "put", "putFirst", "putLast", "addElement", "insertElementAt");
    private static final Set<String> DRAIN = Set.of("remove", "removeFirst", "removeLast", "clear", "take",
            "takeFirst", "takeLast", "drainTo", "poll", "pollFirst", "pollLast", "pop", "removeIf",
            "removeAll", "removeAllElements", "removeElement", "removeElementAt", "retainAll", "setSize",
            "removeFirstOccurrence", "removeLastOccurrence");
    private static final Set<String> VIEWS = Set.of("subList", "reversed", "iterator", "listIterator");

    private GrowingCollections() {
    }

    public static void inspect(Review scan) {
        StartupRegistrations startup = new StartupRegistrations(scan.context().sources());
        for (SourceFile file : scan.context().sources()) {
            for (FieldDeclaration field : file.nodesOf(FieldDeclaration.class)) {
                if (!field.isPrivate() || !field.isFinal()
                        || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
                    continue;
                }
                for (VariableDeclarator variable : field.getVariables()) {
                    if (unbounded(variable) && (field.isStatic() || BeanScopes.isSingletonBean(owner))
                            && !exposedByLombok(field, owner)) {
                        check(scan, startup, variable, owner);
                    }
                }
            }
        }
    }

    private static boolean unbounded(VariableDeclarator field) {
        if (!(ReferenceOrigins.initializer(field) instanceof ObjectCreationExpr creation)
                || creation.getAnonymousClassBody().isPresent()) {
            return false;
        }
        String type = creation.getType().getNameAsString();
        if (GENERAL.contains(type)) {
            return LibraryTypes.isType(creation.getType(), "java.util." + type);
        }
        if (type.equals("LinkedBlockingDeque") || type.equals("LinkedBlockingQueue")) {
            if (!creation.getArguments().isEmpty()) {
                return false;
            }
        } else if (!CONCURRENT.contains(type)) {
            return false;
        }
        return LibraryTypes.isType(creation.getType(), "java.util.concurrent." + type);
    }

    private static boolean exposedByLombok(FieldDeclaration field, ClassOrInterfaceDeclaration owner) {
        return Annotations.hasAny(field, Set.of("Getter"))
                || !field.isStatic() && Annotations.hasAny(owner, Set.of("Data", "Getter", "Value"));
    }

    private static void check(Review scan, StartupRegistrations startup, VariableDeclarator field,
                              ClassOrInterfaceDeclaration owner) {
        if (owner.findFirst(ReturnStmt.class, statement -> statement.getExpression()
                .filter(value -> ReferenceOrigins.identity(value) == field).isPresent()).isPresent()
                || owner.findFirst(MethodReferenceExpr.class, reference ->
                ReferenceOrigins.identity(reference.getScope()) == field).isPresent()) {
            return;
        }
        MethodCallExpr append = null;
        for (MethodCallExpr call : owner.findAll(MethodCallExpr.class)) {
            if (call.getArguments().stream().anyMatch(arg -> ReferenceOrigins.identity(arg) == field)) {
                return;
            }
            String name = call.getNameAsString();
            if (DRAIN.contains(name) && call.getScope().filter(scope -> underlying(scope) == field).isPresent()) {
                return;
            }
            if (append == null && GROW.contains(name) && !call.getArguments().isEmpty()
                    && call.getScope().map(ReferenceOrigins::identity).orElse(null) == field
                    && Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration method
                    && !startup.onlyAtStartup(call)
                    && !CollectionBounds.limits(call, field)
                    && !GuardedAdditions.onlyIfEmpty(scan, owner, field, method, call)) {
                append = call;
            }
        }
        if (append != null) {
            String detail = references(append, field)
                    ? "Сборщик может очистить объект по ссылке, но сама обёртка останется в коллекции. "
                    + "Удаляйте пустые ссылки, например через removeIf или ReferenceQueue"
                    : "Начальная ёмкость не задаёт верхнюю границу. Проверьте срок жизни и механизм удаления записей";
            scan.report(append, "В поле '" + field.getNameAsString() + "' добавляются элементы. " + detail);
        }
    }

    private static Node underlying(Expression value) {
        Expression receiver = value;
        while (receiver instanceof MethodCallExpr call && VIEWS.contains(call.getNameAsString())
                && call.getScope().isPresent()) {
            receiver = call.getScope().get();
        }
        return ReferenceOrigins.identity(receiver);
    }

    private static boolean references(MethodCallExpr append, VariableDeclarator field) {
        Expression element = ReferenceOrigins.source(append.getArgument(append.getArguments().size() - 1));
        return LibraryTypes.argument(field.getType(), 0).filter(type ->
                LibraryTypes.isType(type, "java.lang.ref.WeakReference")
                || LibraryTypes.isType(type, "java.lang.ref.SoftReference")).isPresent()
                || element instanceof ObjectCreationExpr reference
                && (LibraryTypes.isType(reference.getType(), "java.lang.ref.WeakReference")
                || LibraryTypes.isType(reference.getType(), "java.lang.ref.SoftReference"));
    }
}
