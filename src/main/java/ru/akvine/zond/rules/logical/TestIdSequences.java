package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Locale;
import java.util.Set;

/** Технический счётчик для уникальных идентификаторов тестовых записей. */
public final class TestIdSequences {
    private static final Set<String> INCREMENT = Set.of("incrementAndGet", "getAndIncrement");

    private TestIdSequences() {
    }

    public static boolean onlyGeneratesIds(ClassOrInterfaceDeclaration owner, VariableDeclarator field) {
        String name = field.getNameAsString();
        if (!(field.getParentNode().orElse(null) instanceof FieldDeclaration declaration)
                || !declaration.isFinal() || !declaration.isPrivate()
                || field.getInitializer().filter(Expression::isObjectCreationExpr).isEmpty()
                || !(LibraryTypes.isType(field.getType(), "java.util.concurrent.atomic.AtomicInteger")
                        || LibraryTypes.isType(field.getType(), "java.util.concurrent.atomic.AtomicLong"))) {
            return false;
        }
        if (owner.findFirst(FieldAccessExpr.class, access -> access.getNameAsString().equals(name)).isPresent()) {
            return false;
        }
        int uses = 0;
        boolean identifier = false;
        for (NameExpr use : owner.findAll(NameExpr.class, ref -> ref.getNameAsString().equals(name))) {
            if (LocalTypes.findDeclaration(use).orElse(null) != field) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || call.getScope().orElse(null) != use || !INCREMENT.contains(call.getNameAsString())
                    || !idUse(call)) {
                return false;
            }
            uses++;
            identifier |= !(call.getParentNode().orElse(null) instanceof BinaryExpr);
        }
        return uses > 1 && identifier;
    }

    private static boolean comparesWithExpected(NameExpr reference) {
        Node parent = reference.getParentNode().orElse(null);
        if (parent instanceof BinaryExpr comparison) {
            return comparison.getOperator() != BinaryExpr.Operator.PLUS;
        }
        if (parent instanceof MethodCallExpr call) {
            return call.getNameAsString().startsWith("assert") || call.getNameAsString().equals("equals")
                    || call.getNameAsString().equals("isEqualTo");
        }
        return false;
    }

    private static boolean idUse(MethodCallExpr call) {
        Node parent = call.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator local) {
            return local.getNameAsString().toLowerCase(Locale.ROOT).endsWith("id")
                    && Nodes.enclosingCallable(local).filter(method -> method.findFirst(NameExpr.class,
                            reference -> LocalTypes.findDeclaration(reference).orElse(null) == local
                                    && comparesWithExpected(reference)).isEmpty()).isPresent();
        }
        if (parent instanceof MethodCallExpr setter) {
            return setter.getNameAsString().startsWith("set") && setter.getNameAsString().endsWith("Id");
        }
        return parent instanceof BinaryExpr remainder
                && remainder.getOperator() == BinaryExpr.Operator.REMAINDER
                && remainder.getLeft() == call && remainder.getRight().isIntegerLiteralExpr();
    }
}
