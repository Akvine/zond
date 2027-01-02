package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Два чтения одного неизменного ключа совпадают. Два разных параметра тоже могут оказаться равны. */
public final class StableKeys {
    private static final String PREFIX = "binding:";
    private static final Set<String> SCALARS = Set.of("String", "Integer", "Long", "Byte", "Short", "Boolean",
            "Float", "Double", "Character");

    private StableKeys() {
    }

    public static boolean symbolic(String key) {
        return key.startsWith(PREFIX);
    }

    public static String of(Expression value) {
        Expression reference = LocalTypes.aliasReference(value);
        if (!reference.isNameExpr()) {
            return null;
        }
        Node declared = LocalTypes.findDeclaration(reference).orElse(null);
        if (declared instanceof Parameter parameter) {
            if (!(parameter.getParentNode().orElse(null) instanceof CallableDeclaration<?>) || parameter.isVarArgs()) {
                return null;
            }
        } else if (!(declared instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || variable.getInitializer().isEmpty() || Nodes.enclosingLoop(variable).isPresent()) {
            return null;
        }
        Type type = LibraryTypes.declarationType(declared).orElse(null);
        Type actual = LibraryTypes.declared(Nodes.unwrap(value)).orElse(null);
        if (type == null || !type.equals(actual) || !scalar(type) || ConstantValues.isReassigned(declared)
                || declared.getBegin().isEmpty()) {
            return null;
        }
        return PREFIX + reference.asNameExpr().getNameAsString() + "@" + declared.getBegin().get();
    }

    private static boolean scalar(Type type) {
        if (type.isPrimitiveType()) {
            return true;
        }
        String name = LocalTypes.typeName(type);
        return SCALARS.contains(name) && LibraryTypes.isType(type, "java.lang." + name);
    }
}
