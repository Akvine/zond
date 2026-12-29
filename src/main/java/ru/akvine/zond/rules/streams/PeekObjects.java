package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

/** Происхождение контейнера не определяет происхождение его элементов. Копии массивов неглубокие. */
public final class PeekObjects {
    private PeekObjects() {
    }

    public static boolean allocated(Expression expression) {
        return expression.isObjectCreationExpr() || expression.isArrayCreationExpr() || expression.isArrayInitializerExpr();
    }

    public static boolean copied(MethodCallExpr call, ProjectClasses classes) {
        String name = call.getNameAsString();
        if (name.equals("copyOf") || name.equals("copyOfRange")) {
            return LibrarySymbols.on(call, "java.util.Arrays");
        }
        if (!name.equals("clone") || call.getScope().isEmpty() || !call.getArguments().isEmpty()) {
            return false;
        }
        Expression source = Nodes.unwrap(call.getScope().orElseThrow());
        if (source.isArrayCreationExpr() || LibraryTypes.declared(source).filter(Type::isArrayType).isPresent()) {
            return true;
        }
        if (source instanceof FieldAccessExpr access) {
            VariableDeclarator member = member(access, classes);
            return member != null && member.getType().isArrayType();
        }
        return false;
    }

    public static VariableDeclarator member(FieldAccessExpr access, ProjectClasses classes) {
        Expression receiver = Nodes.unwrap(access.getScope());
        if (receiver.isThisExpr()) {
            return LocalTypes.findField(access, access.getNameAsString()).orElse(null);
        }
        Type written = receiver.isObjectCreationExpr() ? receiver.asObjectCreationExpr().getType()
                : LibraryTypes.declared(receiver).orElse(null);
        ClassOrInterfaceDeclaration type = written == null ? null
                : written.toClassOrInterfaceType().flatMap(classes::resolve).orElse(null);
        if (type == null && (written == null || written.isUnknownType())) {
            String name = LocalTypes.typeOf(receiver).orElse("");
            if (name.isEmpty() || !(ProjectDeclarations.of(access).find(name, access).orElse(null)
                    instanceof ClassOrInterfaceDeclaration declared)) {
                return null;
            }
            type = declared;
        }
        return type == null ? null : DeclaredMembers.of(type).field(access.getNameAsString()).orElse(null);
    }

    public static boolean initializedHere(FieldAccessExpr access, ProjectClasses classes) {
        VariableDeclarator member = member(access, classes);
        if (member == null || !(member.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || field.isStatic() || member.getInitializer().map(Nodes::unwrap).filter(PeekObjects::allocated).isEmpty()) {
            return false;
        }
        return field.isFinal() || field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                && owner.getConstructors().isEmpty() && owner.getMembers().stream().noneMatch(m -> m.isInitializerDeclaration());
    }
}
