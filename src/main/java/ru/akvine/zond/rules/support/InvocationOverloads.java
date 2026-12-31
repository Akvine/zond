package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Выбор наиболее специфичной сигнатуры в первой применимой фазе вызова Java. */
public final class InvocationOverloads {
    public enum Phase {
        STRICT, BOXING, VARARGS
    }

    public record Candidate(MethodDeclaration method, List<InvocationType> parameters, boolean varargs) {
        public InvocationType at(int index, Phase phase) {
            if (phase == Phase.VARARGS && index >= parameters.size() - 1) {
                return parameters.getLast().component();
            }
            return parameters.get(index);
        }

        public boolean applicable(List<InvocationType> arguments, Phase phase) {
            if (phase == Phase.VARARGS) {
                if (!varargs || arguments.size() < parameters.size() - 1) {
                    return false;
                }
            } else if (arguments.size() != parameters.size()) {
                return false;
            }
            for (int i = 0; i < arguments.size(); i++) {
                if (!at(i, phase).accepts(arguments.get(i), phase != Phase.STRICT)) {
                    return false;
                }
            }
            return true;
        }

        public boolean moreSpecificThan(Candidate other, int arity, Phase phase) {
            int length = phase == Phase.VARARGS ? arity + 1 : arity;
            for (int i = 0; i < length; i++) {
                if (!other.at(i, phase).accepts(at(i, phase), false)) {
                    return false;
                }
            }
            return true;
        }
    }

    private InvocationOverloads() {
    }

    public static Optional<MethodDeclaration> select(MethodCallExpr site, TypeDeclaration<?> receiver,
                                                      List<MethodDeclaration> methods) {
        if (methods.size() < 2 || methods.size() > 32 || site.getTypeArguments().isPresent()
                || site.getArguments().size() > 16) {
            return Optional.empty();
        }
        List<InvocationType> arguments = new ArrayList<>(site.getArguments().size());
        for (Expression expression : site.getArguments()) {
            InvocationType type = InvocationType.argument(expression);
            if (type == null) {
                return SharedParameterOverloads.select(site, receiver, methods);
            }
            arguments.add(type);
        }
        return select(receiver, methods, arguments)
                .or(() -> SharedParameterOverloads.select(site, receiver, methods));
    }

    public static Optional<MethodDeclaration> select(TypeDeclaration<?> receiver, List<MethodDeclaration> methods,
                                                      List<InvocationType> arguments) {
        List<Candidate> candidates = new ArrayList<>();
        for (MethodDeclaration method : methods) {
            if (!MethodSignatures.acceptsArity(method, arguments.size())) {
                continue;
            }
            Candidate candidate = candidate(method, receiver);
            if (candidate == null) {
                return Optional.empty();
            }
            candidates.add(candidate);
        }
        for (Phase phase : Phase.values()) {
            List<Candidate> applicable = candidates.stream()
                    .filter(candidate -> candidate.applicable(arguments, phase)).toList();
            if (!applicable.isEmpty()) {
                return mostSpecific(applicable, arguments.size(), phase);
            }
        }
        return Optional.empty();
    }

    public static Candidate candidate(MethodDeclaration method, TypeDeclaration<?> receiver) {
        if (!method.getTypeParameters().isEmpty()) {
            return null;
        }
        List<InvocationType> parameters = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            MethodSignatures.ParameterType type = MethodSignatures.parameterType(parameter, receiver);
            InvocationType parameterType = InvocationType.written(type.element(), type.dimensions());
            if (parameterType == null) {
                return null;
            }
            parameters.add(parameterType);
        }
        boolean varargs = method.getParameters().getLast().filter(Parameter::isVarArgs).isPresent();
        return new Candidate(method, parameters, varargs);
    }

    public static Optional<MethodDeclaration> mostSpecific(List<Candidate> applicable, int arity, Phase phase) {
        if (applicable.size() == 1) {
            return Optional.of(applicable.getFirst().method());
        }
        MethodDeclaration best = null;
        for (Candidate candidate : applicable) {
            if (applicable.stream().allMatch(other -> candidate.moreSpecificThan(other, arity, phase))) {
                if (best != null) {
                    return Optional.empty();
                }
                best = candidate.method();
            }
        }
        return Optional.ofNullable(best);
    }
}
