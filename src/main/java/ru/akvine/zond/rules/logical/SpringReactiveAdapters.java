package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Первый конвертер получает экземпляр типа, с которым зарегистрирован адаптер. Обратный получает Publisher. */
public final class SpringReactiveAdapters {
    private static final String REGISTRY = "org.springframework.core.ReactiveAdapterRegistry";
    private static final String DESCRIPTOR = "org.springframework.core.ReactiveTypeDescriptor";
    private static final Set<String> FACTORIES = Set.of("singleOptionalValue", "singleRequiredValue",
            "multiValue", "noValue", "nonDeferredAsyncValue");

    private SpringReactiveAdapters() {
    }

    public static boolean accepts(CastExpr cast) {
        Node source = LocalTypes.findDeclaration(Nodes.unwrap(cast.getExpression())).orElse(null);
        if (!(source instanceof Parameter parameter)
                || !(parameter.getParentNode().orElse(null) instanceof LambdaExpr adapter)
                || adapter.getParameters().size() != 1
                || !(adapter.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || call.getArguments().size() != 3 || call.getArgument(1) != adapter
                || !(call.getNameAsString().equals("registerReactiveType")
                    || call.getNameAsString().equals("registerReactiveTypeOverride"))
                || ConstantValues.isReassigned(parameter) || !registry(call)) {
            return false;
        }
        Expression descriptor = LocalTypes.initialExpression(call.getArgument(0));
        if (!(descriptor instanceof MethodCallExpr factory) || !FACTORIES.contains(factory.getNameAsString())
                || factory.getArguments().size() != (factory.getNameAsString().equals("singleRequiredValue") ? 1 : 2)
                || !(Nodes.unwrap(factory.getArgument(0)) instanceof ClassExpr literal) || !descriptor(factory)) {
            return false;
        }
        return literal.getType().isClassOrInterfaceType() && cast.getType().isClassOrInterfaceType()
                && LibraryTypes.qualifiedName(literal.getType().asClassOrInterfaceType())
                .equals(LibraryTypes.qualifiedName(cast.getType().asClassOrInterfaceType()));
    }

    public static boolean registry(MethodCallExpr call) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null || scope.isThisExpr()) {
            return call.findAncestor(TypeDeclaration.class).flatMap(type -> type.getFullyQualifiedName())
                    .filter(REGISTRY::equals).isPresent();
        }
        return LibraryTypes.isType(scope, REGISTRY) || LibraryTypes.declared(scope).flatMap(Type::toClassOrInterfaceType)
                .map(LibraryTypes::qualifiedName).filter(REGISTRY::equals).isPresent();
    }

    public static boolean descriptor(MethodCallExpr factory) {
        if (LibrarySymbols.qualified(factory, DESCRIPTOR)) {
            return true;
        }
        Expression scope = factory.getScope().orElse(null);
        return scope != null && scope.isNameExpr() && LocalTypes.findDeclaration(scope).isEmpty()
                && ProjectDeclarations.of(scope).find(scope.asNameExpr().getNameAsString(), scope)
                .flatMap(TypeDeclaration::getFullyQualifiedName).filter(DESCRIPTOR::equals).isPresent();
    }
}
