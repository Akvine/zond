package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.Types;

import java.util.Set;

/** Выводим отсутствие Comparable только для фактического типа, а не для обобщённого параметра очереди. */
public final class HeapItems {
    private static final Set<String> MARKERS = Set.of("Serializable", "Cloneable", "java.io.Serializable",
            "java.lang.Cloneable");
    private static final Set<String> ORDINARY = Set.of("ArrayList", "LinkedList", "HashMap", "HashSet",
            "ArrayDeque", "LinkedHashMap", "LinkedHashSet", "PriorityQueue", "Random");

    private HeapItems() {
    }

    public static void inspect(Review scan) {
        scan.calls("add", "offer", "put", "addAll").filter(call -> call.getScope().isPresent()
                && call.getArguments().size() == 1).forEach(call -> check(scan, call));
    }

    private static void check(Review scan, MethodCallExpr call) {
        Expression receiver = LocalTypes.initialExpression(call.getScope().orElseThrow());
        if (!(receiver instanceof ObjectCreationExpr creation)
                || !QueueTypes.priority(QueueTypes.implementation(creation)) || !natural(creation)) {
            return;
        }
        Expression value = LocalTypes.initialExpression(call.getArgument(0));
        if (call.getNameAsString().equals("addAll")) {
            if (!(value instanceof MethodCallExpr factory) || !factory.getNameAsString().equals("of")
                    || !LibrarySymbols.qualified(factory, "java.util.List")
                    || factory.getArguments().stream().noneMatch(HeapItems::unsortable)) {
                return;
            }
        } else if (!unsortable(value)) {
            return;
        }
        if (!CodeContexts.handlesRuntimeFailure(call, "ClassCastException")) {
            scan.report(call, "Очереди с естественным порядком нужен Comparable. "
                    + "Передайте Comparator для фактического типа данных");
        }
    }

    private static boolean natural(ObjectCreationExpr creation) {
        if (creation.getArguments().isEmpty()) {
            return true;
        }
        if (creation.getArguments().size() == 2) {
            return LocalTypes.initialExpression(creation.getArgument(1)).isNullLiteralExpr();
        }
        Expression arg = LocalTypes.initialExpression(creation.getArgument(0));
        return arg.isIntegerLiteralExpr() || LocalTypes.typeOf(arg).filter(name ->
                name.equals("int") || name.equals("Integer")).isPresent();
    }

    private static boolean unsortable(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        if (value.isArrayCreationExpr() || LocalTypes.typeOf(value).orElse("").endsWith("[]")) {
            return true;
        }
        boolean known = value instanceof ObjectCreationExpr direct && direct.getAnonymousClassBody().isEmpty();
        if (known) {
            String name = value.asObjectCreationExpr().getType().getNameAsString();
            if (ORDINARY.contains(name) && LibraryTypes.isType(value.asObjectCreationExpr().getType(), "java.util." + name)
                    || name.equals("Object") && LibraryTypes.isType(value.asObjectCreationExpr().getType(), "java.lang.Object")) {
                return true;
            }
        }
        TypeDeclaration<?> declaration = Types.projectType(value).orElseGet(() -> local(value));
        if (declaration instanceof RecordDeclaration record) {
            return record.getImplementedTypes().stream().allMatch(item -> MARKERS.contains(item.getNameWithScope()));
        }
        return declaration instanceof ClassOrInterfaceDeclaration type && !type.isInterface()
                && (known || type.isFinal()) && type.getExtendedTypes().isEmpty()
                && type.getImplementedTypes().stream().allMatch(item -> MARKERS.contains(item.getNameWithScope()));
    }

    private static TypeDeclaration<?> local(Expression expression) {
        String name = LocalTypes.typeOf(expression).orElse("");
        return name.isEmpty() ? null : ProjectDeclarations.of(expression).find(name, expression).orElse(null);
    }
}
