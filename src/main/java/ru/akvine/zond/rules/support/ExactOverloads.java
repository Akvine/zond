package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.AccessSpecifier;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.logic.MethodResolutionLogic;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistMethodDeclaration;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.StaticMemberImports;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** После сбоя вывода обобщённых типов используем только однозначную сигнатуру без преобразований аргумента. */
public final class ExactOverloads {
    private ExactOverloads() {
    }

    /** Проверяем получателя до обычного поиска. У типа элемента может быть одноимённый метод. */
    public static ResolvedMethodDeclaration projected(MethodCallExpr call, MethodCallExpr receiver) {
        ResolvedType projected = DeclaredResults.known(receiver);
        if (projected == null || !projected.isReferenceType() || call.getArguments().size() > 1) {
            return null;
        }
        try {
            ResolvedReferenceTypeDeclaration owner = projected.asReferenceType().getTypeDeclaration().orElseThrow();
            if (call.getArguments().isEmpty()) {
                return select(owner, call, List.of(), false).orElse(null);
            }
            Expression argument = Nodes.unwrap(call.getArgument(0));
            if (argument.isLambdaExpr() || argument.isMethodReferenceExpr() || argument.isNullLiteralExpr()) {
                return null;
            }
            ResolvedType actual = Types.resolve(argument).orElse(null);
            if (actual == null || !actual.isPrimitive() && !actual.isReferenceType() && !actual.isArray()) {
                return null;
            }
            SymbolReference<ResolvedMethodDeclaration> selected = MethodResolutionLogic.solveMethodInType(
                    owner, call.getNameAsString(), List.of(actual), false);
            if (!selected.isSolved() || !(selected.getCorrespondingDeclaration() instanceof JavassistMethodDeclaration method)
                    || method.isStatic() || method.accessSpecifier() != AccessSpecifier.PUBLIC
                    || !method.getTypeParameters().isEmpty() || method.hasVariadicParameter() || method.getNumberOfParams() != 1) {
                return null;
            }
            ResolvedType formal = method.getParam(0).getType();
            return !formal.isTypeVariable() && formal.isAssignableBy(actual) ? method : null;
        } catch (RuntimeException | StackOverflowError unavailable) {
            return null;
        }
    }

    public static Optional<ResolvedMethodDeclaration> recover(MethodCallExpr call) {
        if (call.getArguments().size() > 1 || call.getTypeArguments().isPresent()) {
            return Optional.empty();
        }
        try {
            Expression argument = call.getArguments().isEmpty() ? null : Nodes.unwrap(call.getArgument(0));
            Expression scope = call.getScope().orElse(null);
            if (scope == null && argument instanceof MethodCallExpr input) {
                return imported(call, input);
            }
            if (scope instanceof MethodCallExpr receiver) {
                if (StaticOverloads.eligible(receiver)) {
                    return chained(call, receiver, argument);
                }
                if (argument == null && receiver.getArguments().size() == 1
                        && receiver.getArgument(0) instanceof MethodCallExpr input && ClassLiteralCollections.factory(input) != null) {
                    return unambiguousMember(call, receiver);
                }
            }
            if (scope != null && argument instanceof MethodCallExpr factory) {
                MethodDeclaration result = ClassLiteralCollections.receiverMethod(call, ClassLiteralCollections.factory(factory));
                if (result != null) {
                    return Optional.of(result.resolve());
                }
            }
        } catch (RuntimeException | StackOverflowError unavailable) {
            // Отсутствие класса у самой сигнатуры не позволяет выбрать метод.
        }
        return Optional.empty();
    }

    /** В цепочке builder.with(...).build() сбой на фабрике аргумента скрывает и следующий вызов. */
    public static Optional<ResolvedMethodDeclaration> unambiguousMember(MethodCallExpr call, MethodCallExpr receiver) {
        ResolvedType result = Types.concreteSourceResult(receiver).orElse(null);
        if (result == null || !result.isReferenceType()) {
            return Optional.empty();
        }
        ResolvedReferenceTypeDeclaration owner = result.asReferenceType().getTypeDeclaration().orElseThrow();
        SymbolReference<ResolvedMethodDeclaration> selected =
                MethodResolutionLogic.solveMethodInType(owner, call.getNameAsString(), List.of());
        if (!selected.isSolved()) {
            return Optional.empty();
        }
        ResolvedMethodDeclaration method = selected.getCorrespondingDeclaration();
        if (method.isStatic() || method.getNumberOfParams() != 0 || !method.getTypeParameters().isEmpty()
                || method.accessSpecifier() != AccessSpecifier.PUBLIC) {
            return Optional.empty();
        }
        return Optional.of(method);
    }

    /** В теле локального метода может использоваться отсутствующий класс. Тип его результата записан явно. */
    public static Optional<ResolvedMethodDeclaration> imported(MethodCallExpr call, MethodCallExpr input) {
        if (!StaticOverloads.eligible(call) || input.getScope().filter(scope ->
                !scope.isNameExpr() && !scope.isThisExpr()).isPresent()) {
            return Optional.empty();
        }
        CompilationUnit unit = call.findCompilationUnit().orElseThrow();
        Set<String> owners = StaticMemberImports.of(unit).owners(call.getNameAsString());
        if (owners.size() != 1 || !StaticMemberImports.matches(call, owners.iterator().next())
                || Types.declaration(input).filter(method -> method.getType().isPrimitiveType()).isEmpty()) {
            return Optional.empty();
        }
        ResolvedType argument = Types.concreteSourceResult(input).orElse(null);
        if (argument == null || !argument.isPrimitive()) {
            return Optional.empty();
        }
        TypeSolver solver = unit.getData(FileSystemSourceLoader.TYPE_SOLVER);
        ResolvedReferenceTypeDeclaration owner = solver.solveType(owners.iterator().next());
        Optional<ResolvedMethodDeclaration> method = select(owner, call, List.of(argument), true);
        method.ifPresent(selected -> CallOverloads.remember(call, selected, new CallOverloads.Signature("", argument.describe())));
        return method;
    }

    public static Optional<ResolvedMethodDeclaration> chained(MethodCallExpr call, MethodCallExpr receiver,
                                                               Expression argument) {
        CallOverloads.ImportedMethod from = CallOverloads.importedMethod(receiver);
        if (from == null || !from.method().getTypeParameters().isEmpty() || !from.method().getReturnType().isReferenceType()) {
            return Optional.empty();
        }
        ResolvedReferenceTypeDeclaration owner = from.method().getReturnType().asReferenceType()
                .getTypeDeclaration().orElseThrow();
        if (argument == null) {
            return select(owner, call, List.of(), false);
        }
        if (!argument.isLiteralExpr() && !argument.isNameExpr() && !argument.isFieldAccessExpr()) {
            return Optional.empty();
        }
        ResolvedType type = Types.resolve(argument).orElse(null);
        return type != null && type.isPrimitive() ? select(owner, call, List.of(type), false) : Optional.empty();
    }

    public static Optional<ResolvedMethodDeclaration> select(ResolvedReferenceTypeDeclaration owner,
                                                             MethodCallExpr call, List<ResolvedType> arguments,
                                                             boolean staticOnly) {
        SymbolReference<ResolvedMethodDeclaration> match = MethodResolutionLogic.solveMethodInType(
                owner, call.getNameAsString(), arguments, staticOnly);
        if (!match.isSolved() || !(match.getCorrespondingDeclaration() instanceof JavassistMethodDeclaration method)
                || method.isStatic() != staticOnly || method.accessSpecifier() != AccessSpecifier.PUBLIC
                || !method.getTypeParameters().isEmpty() || method.hasVariadicParameter()
                || method.getNumberOfParams() != arguments.size()
                || !arguments.isEmpty() && !arguments.getFirst().equals(method.getParam(0).getType())) {
            return Optional.empty();
        }
        return Optional.of(method);
    }
}
