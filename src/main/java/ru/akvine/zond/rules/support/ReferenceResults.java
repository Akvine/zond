package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.logic.ConstructorResolutionLogic;
import com.github.javaparser.resolution.logic.MethodResolutionLogic;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.resolution.model.typesystem.ReferenceTypeImpl;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;

import java.util.List;
import java.util.Optional;

/** Вывод результата ссылки на метод для функции с одним входом. */
public final class ReferenceResults {
    private ReferenceResults() {
    }

    /** Для value::method входом служит аргумент, для Type::getter входом служит получатель. */
    public static Optional<ResolvedType> of(MethodReferenceExpr reference, ResolvedType input, TypeSolver solver) {
        if (reference.getIdentifier().equals("new")) {
            return constructed(reference, input, solver);
        }
        Optional<ResolvedReferenceType> bound = boundReceiver(reference);
        ResolvedMethodDeclaration method = bound.isPresent()
                ? select(bound.get(), reference.getIdentifier(), input) : unbound(reference, input);
        if (method == null || method.hasVariadicParameter() || !method.getTypeParameters().isEmpty()) {
            return Optional.empty();
        }
        Optional<ResolvedReferenceType> owner = Optional.empty();
        if (!method.isStatic()) {
            ResolvedType receiver = bound.<ResolvedType>map(type -> type).orElse(input);
            owner = GenericSignatures.project(receiver, method.declaringType().getQualifiedName());
            if (owner.isEmpty()) {
                return Optional.empty();
            }
        }
        if (method.isStatic() || bound.isPresent()) {
            if (method.getNumberOfParams() != 1
                    || !GenericSignatures.substitute(method.getParam(0).getType(), owner).isAssignableBy(input)) {
                return Optional.empty();
            }
        } else if (method.getNumberOfParams() != 0) {
            return Optional.empty();
        }
        ResolvedType result = GenericSignatures.substitute(method.getReturnType(), owner);
        if (result.isPrimitive()) {
            return Optional.of(new ReferenceTypeImpl(solver.solveType(result.asPrimitive().getBoxTypeQName())));
        }
        return result.isReferenceType() || result.isArray() ? Optional.of(result) : Optional.empty();
    }

    // Для String::getBytes решатель иногда выбирает getBytes(String). У Function<String, byte[]>
    // весь вход занимает сам получатель, поэтому подходит только экземплярная перегрузка без аргументов.
    public static ResolvedMethodDeclaration unbound(MethodReferenceExpr reference, ResolvedType input) {
        ResolvedMethodDeclaration selected;
        try {
            selected = reference.resolve();
        } catch (RuntimeException unavailable) {
            return resolveOnType(reference, input);
        }
        if (selected.isStatic() || selected.getNumberOfParams() == 0) {
            return selected;
        }
        if (ReferenceOverloads.bound(reference)) {
            return null;
        }
        SymbolReference<ResolvedMethodDeclaration> candidate = MethodResolutionLogic.solveMethodInType(
                selected.declaringType(), reference.getIdentifier(), List.of());
        if (!candidate.isSolved() || candidate.getCorrespondingDeclaration().isStatic()) {
            return null;
        }
        return candidate.getCorrespondingDeclaration();
    }

    // Если контекст предыдущего map восстановлен самим Zond, JavaParser не знает входа функции.
    public static ResolvedMethodDeclaration resolveOnType(MethodReferenceExpr reference, ResolvedType input) {
        if (!reference.getScope().isTypeExpr() || ReferenceOverloads.bound(reference)) {
            return null;
        }
        ResolvedReferenceTypeDeclaration owner = Types.resolve(reference.getScope().asTypeExpr().getType())
                .filter(ResolvedType::isReferenceType).map(ResolvedType::asReferenceType)
                .flatMap(ResolvedReferenceType::getTypeDeclaration).orElse(null);
        if (owner == null) {
            return null;
        }
        String name = reference.getIdentifier();
        SymbolReference<ResolvedMethodDeclaration> member =
                MethodResolutionLogic.solveMethodInType(owner, name, List.of());
        SymbolReference<ResolvedMethodDeclaration> function =
                MethodResolutionLogic.solveMethodInType(owner, name, List.of(input), true);
        boolean instance = member.isSolved() && !member.getCorrespondingDeclaration().isStatic()
                && GenericSignatures.project(input, owner.getQualifiedName()).isPresent();
        boolean factory = function.isSolved() && function.getCorrespondingDeclaration().isStatic();
        if (instance == factory) {
            return null;
        }
        return instance ? member.getCorrespondingDeclaration() : function.getCorrespondingDeclaration();
    }

    public static Optional<ResolvedReferenceType> boundReceiver(MethodReferenceExpr reference) {
        Expression scope = Nodes.unwrap(reference.getScope());
        if (!scope.isTypeExpr() && !scope.isNameExpr()) {
            return Types.resolve(scope).filter(ResolvedType::isReferenceType).map(ResolvedType::asReferenceType);
        }
        String name = scope.isTypeExpr() ? scope.asTypeExpr().getType().asString() : scope.asNameExpr().getNameAsString();
        Node binding = LocalTypes.findDeclaration(reference, name).orElse(null);
        if (binding instanceof Parameter parameter) {
            return Types.resolve(parameter.getType()).filter(ResolvedType::isReferenceType)
                    .map(ResolvedType::asReferenceType);
        }
        if (binding instanceof VariableDeclarator variable && !variable.getType().isVarType()) {
            return Types.resolve(variable.getType()).filter(ResolvedType::isReferenceType)
                    .map(ResolvedType::asReferenceType);
        }
        return Optional.empty();
    }

    public static ResolvedMethodDeclaration select(ResolvedReferenceType receiver, String name, ResolvedType input) {
        ResolvedReferenceTypeDeclaration type = receiver.getTypeDeclaration().orElseThrow();
        SymbolReference<ResolvedMethodDeclaration> selected =
                MethodResolutionLogic.solveMethodInType(type, name, List.of(input));
        if (!selected.isSolved() || selected.getCorrespondingDeclaration().isStatic()) {
            return null;
        }
        return selected.getCorrespondingDeclaration();
    }

    public static Optional<ResolvedType> constructed(MethodReferenceExpr reference, ResolvedType input, TypeSolver solver) {
        if (!reference.getScope().isTypeExpr()) {
            return Optional.empty();
        }
        ResolvedType output = Types.resolve(reference.getScope().asTypeExpr().getType()).orElse(null);
        if (output == null || !output.isReferenceType() || output.asReferenceType().isRawType()) {
            return Optional.empty();
        }
        ResolvedReferenceTypeDeclaration type = output.asReferenceType().getTypeDeclaration().orElseThrow();
        if (!ConstructorResolutionLogic.findMostApplicable(type.getConstructors(), List.of(input), solver).isSolved()) {
            return Optional.empty();
        }
        return Optional.of(output);
    }
}
