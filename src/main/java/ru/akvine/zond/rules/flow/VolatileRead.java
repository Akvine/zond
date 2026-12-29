package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Проверка volatile-ссылки говорит о первом чтении, но не гарантирует значение второго. */
public record VolatileRead(FieldDeclaration field, String name, MethodDeclaration getter) {
    private static final Set<String> NULLABLE = Set.of("Nullable", "CheckForNull");
    private static final String RESET = "поле volatile может быть сброшено в null между проверкой и повторным чтением";
    private static final String POSSIBLE = "проверка предыдущего чтения volatile не гарантирует значение следующего";

    public static VolatileRead of(Expression read, FlowState state) {
        if (read instanceof MethodCallExpr call) {
            if (!call.getArguments().isEmpty()) {
                return null;
            }
            MethodDeclaration getter = state.accessorTarget(call);
            String name = FlowAccessPaths.returnedField(getter);
            if (name != null && getter.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner) {
                return from(owner, name, getter);
            }
            return null;
        }
        if (read instanceof FieldAccessExpr access && !access.getScope().isThisExpr()) {
            Expression receiver = Nodes.unwrap(access.getScope());
            TypeDeclaration<?> owner = LocalTypes.typeOf(receiver)
                    .flatMap(type -> ProjectDeclarations.of(receiver).find(type, receiver)).orElse(null);
            return owner == null ? null : from(owner, access.getNameAsString(), null);
        }
        if ((read instanceof NameExpr || read instanceof FieldAccessExpr)
                && LocalTypes.findDeclaration(read).orElse(null) instanceof VariableDeclarator member
                && member.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isVolatile()) {
            return new VolatileRead(field, member.getNameAsString(), null);
        }
        return null;
    }

    public static VolatileRead from(TypeDeclaration<?> owner, String name, MethodDeclaration getter) {
        FieldDeclaration field = FlowFields.declaration(owner, name).orElse(null);
        return field != null && field.isVolatile() ? new VolatileRead(field, name, getter) : null;
    }

    public boolean nullable() {
        return Annotations.hasAny(field, NULLABLE) || getter != null && Annotations.hasAny(getter, NULLABLE);
    }

    public static boolean checked(Expression read, String key, Node check, FlowState state) {
        VolatileRead source = of(read, state);
        if (source == null) {
            return false;
        }
        FlowValue repeated = source.nextRead(check);
        if (repeated == null) {
            return false;
        }
        state.rememberRead(key, repeated, FlowAccesses.namesIn(read));
        return true;
    }

    public FlowValue nextRead(Node check) {
        VolatileWrites writes = VolatileWrites.of(this);
        if (writes.onlyNonNull()) {
            return null;
        }
        if (writes.resets()) {
            return FlowValue.maybeNull(RESET, check);
        }
        return nullable() ? FlowValue.maybeNull(POSSIBLE, check) : null;
    }

    public static boolean repeated(FlowValue value) {
        return RESET.equals(value.reason()) || POSSIBLE.equals(value.reason());
    }

    public static Confidence confidence(FlowValue value) {
        return RESET.equals(value.reason()) ? Confidence.PROBABLE : Confidence.SUSPICION;
    }
}
