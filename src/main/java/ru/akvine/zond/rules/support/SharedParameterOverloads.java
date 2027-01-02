package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.InvocationOverloads.Candidate;
import ru.akvine.zond.rules.support.InvocationOverloads.Phase;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Общие параметры одной группы перегрузок не различают кандидатов, даже если их тип отсутствует в classpath. */
public final class SharedParameterOverloads {
    private SharedParameterOverloads() {
    }

    public static Optional<MethodDeclaration> select(MethodCallExpr site, TypeDeclaration<?> receiver,
                                                      List<MethodDeclaration> methods) {
        int arity = site.getArguments().size();
        if (arity < 2 || methods.size() < 2 || arity > 16 || methods.size() > 32 || site.getTypeArguments().isPresent()) {
            return Optional.empty();
        }
        MethodDeclaration first = methods.getFirst();
        for (MethodDeclaration method : methods) {
            if (method.getParameters().size() != arity || method.getParameter(arity - 1).isVarArgs()
                    || !method.getTypeParameters().equals(first.getTypeParameters())
                    || method.getParentNode().orElse(null) != first.getParentNode().orElse(null)) {
                return Optional.empty();
            }
        }
        List<Integer> positions = new ArrayList<>();
        for (int i = 0; i < arity; i++) {
            if (!sameType(methods, i)) {
                positions.add(i);
            }
        }
        if (positions.isEmpty() || positions.size() == arity) {
            return Optional.empty();
        }
        if (!first.getTypeParameters().isEmpty()) {
            return ReifiableParameters.select(site, methods, positions);
        }
        List<InvocationType> arguments = new ArrayList<>(positions.size());
        for (int index : positions) {
            InvocationType actual = InvocationType.argument(site.getArgument(index));
            if (actual == null) {
                return ReifiableParameters.select(site, methods, positions);
            }
            arguments.add(actual);
        }
        List<Candidate> strict = new ArrayList<>();
        List<Candidate> loose = new ArrayList<>();
        for (MethodDeclaration method : methods) {
            Candidate candidate = slice(method, receiver, positions);
            if (candidate == null) {
                return ReifiableParameters.select(site, methods, positions);
            }
            if (candidate.applicable(arguments, Phase.STRICT)) {
                strict.add(candidate);
            }
            if (candidate.applicable(arguments, Phase.BOXING)) {
                loose.add(candidate);
            }
        }
        // Общий аргумент может потребовать распаковки. Если это меняет выбор, разрешение неоднозначно.
        Optional<MethodDeclaration> boxed = InvocationOverloads.mostSpecific(loose, arguments.size(), Phase.BOXING);
        if (strict.isEmpty() || boxed.isEmpty()) {
            return boxed;
        }
        return InvocationOverloads.mostSpecific(strict, arguments.size(), Phase.STRICT)
                .filter(winner -> winner == boxed.get());
    }

    public static boolean sameType(List<MethodDeclaration> methods, int index) {
        Parameter first = methods.getFirst().getParameter(index);
        for (int i = 1; i < methods.size(); i++) {
            if (!first.getType().equals(methods.get(i).getParameter(index).getType())) {
                return false;
            }
        }
        return true;
    }

    public static Candidate slice(MethodDeclaration method, TypeDeclaration<?> receiver, List<Integer> positions) {
        List<InvocationType> parameters = new ArrayList<>(positions.size());
        for (int index : positions) {
            MethodSignatures.ParameterType type = MethodSignatures.parameterType(method.getParameter(index), receiver);
            InvocationType parameter = InvocationType.written(type.element(), type.dimensions());
            if (parameter == null) {
                return null;
            }
            parameters.add(parameter);
        }
        return new Candidate(method, parameters, false);
    }
}
