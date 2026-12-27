package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;
import java.util.function.Predicate;

/** Элементы, добавленные в локальный буфер на том же прямом пути до публикации. */
public final class StoredElements {
    private static final Set<String> LISTS = Set.of("ArrayList", "LinkedList", "ArrayDeque", "HashSet", "LinkedHashSet");
    private static final Set<String> APPEND = Set.of("add", "addFirst", "addLast", "offer", "push");
    private static final Set<String> READ = Set.of("isEmpty", "size", "get", "contains", "peek", "getFirst");

    private StoredElements() {
    }

    public static boolean retains(VariableDeclarator variable, MethodCallExpr storage, Predicate<Expression> retained) {
        if (!(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || !(variable.getInitializer().orElse(null) instanceof ObjectCreationExpr creation)
                || !LISTS.contains(creation.getType().getNameAsString())
                || !LibraryTypes.isType(creation.getType(), "java.util." + creation.getType().getNameAsString())
                || creation.getAnonymousClassBody().isPresent()) {
            return false;
        }
        Statement declaration = variable.findAncestor(Statement.class).orElse(null);
        if (declaration == null || !(declaration.getParentNode().orElse(null) instanceof BlockStmt block)
                || !Nodes.isInside(storage, block) || block.findFirst(MethodReferenceExpr.class,
                method -> ReferenceOrigins.identity(method.getScope()) == variable).isPresent()) {
            return false;
        }
        boolean found = false;
        for (MethodCallExpr call : block.findAll(MethodCallExpr.class)) {
            if (call == storage) {
                continue;
            }
            if (call.getArguments().stream().anyMatch(value -> ReferenceOrigins.identity(value) == variable)) {
                return false;
            }
            if (call.getScope().map(ReferenceOrigins::identity).orElse(null) != variable) {
                continue;
            }
            if (APPEND.contains(call.getNameAsString()) && !call.getArguments().isEmpty()) {
                if (call.getParentNode().filter(Statement.class::isInstance).flatMap(Node::getParentNode).orElse(null) == block
                        && call.getEnd().isPresent() && storage.getBegin().isPresent()
                        && call.getEnd().get().isBefore(storage.getBegin().get())
                        && retained.test(call.getArgument(call.getArguments().size() - 1))) {
                    found = true;
                }
            } else if (!READ.contains(call.getNameAsString())) {
                return false;
            }
        }
        return found;
    }
}
