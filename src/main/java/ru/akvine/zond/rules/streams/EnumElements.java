package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** name и ordinal инъективны только для одного перечисления и при отсутствии повторов самих констант. */
public final class EnumElements {
    private EnumElements() {
    }

    public static boolean constants(Expression input) {
        if (!(Nodes.unwrap(input) instanceof MethodCallExpr call) || !call.getArguments().isEmpty()) {
            return false;
        }
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        if (call.getNameAsString().equals("getEnumConstants")) {
            return scope != null && (scope.isClassExpr() || LocalTypes.typeOf(scope).filter("Class"::equals).isPresent());
        }
        if (!call.getNameAsString().equals("values")) {
            return false;
        }
        if (scope == null) {
            for (Node node = call; node != null; node = node.getParentNode().orElse(null)) {
                if (node instanceof TypeDeclaration<?>) {
                    return node instanceof EnumDeclaration;
                }
            }
            return false;
        }
        if (!scope.isNameExpr() && !scope.isFieldAccessExpr() || LocalTypes.findDeclaration(scope).isPresent()) {
            return false;
        }
        String owner = scope.toString();
        return ProjectDeclarations.of(call).find(owner, call).filter(TypeDeclaration::isEnumDeclaration).isPresent();
    }

    public static boolean element(Expression input, int index) {
        return LibraryTypes.declared(input).flatMap(type -> LibraryTypes.argument(type, index))
                .filter(EnumElements::sameEnum).isPresent();
    }

    public static boolean sameEnum(Type type) {
        if (!(type instanceof ClassOrInterfaceType named)) {
            return false;
        }
        String name = named.getNameWithScope();
        if (ProjectDeclarations.of(type).find(name, named).filter(TypeDeclaration::isEnumDeclaration).isPresent()) {
            return true;
        }
        return LibraryTypes.parameter(named, name).stream().flatMap(parameter -> parameter.getTypeBound().stream())
                .anyMatch(bound -> LibraryTypes.compatible(bound, "java.lang.Enum")
                        && LibraryTypes.argument(bound, 0).filter(argument -> argument.asString().equals(name)).isPresent());
    }
}
