package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.TransactionFacts;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** Фактические значения на месте вызова. Порядок параметров и границы строк значимы. */
public record ReadUse(Key key, ReadSource source, ReadConditions conditions, MethodCallExpr origin,
                      ReadConditions before, ReadConditions after) {
    public record Key(String operation, ReadValue receiver, List<ReadValue> arguments) {
        public Key {
            arguments = List.copyOf(arguments);
        }

        public boolean dependsOn(String root) {
            return receiver.root().equals(root) || arguments.stream().anyMatch(value -> value.root().equals(root));
        }

        public List<String> labels() {
            return arguments.stream().map(ReadValue::label).flatMap(Optional::stream).toList();
        }
    }

    public static List<ReadUse> reads(MethodCallExpr call, ReadSource source, MethodDeclaration summary,
                                      RepositoryBindings repositories) {
        Expression scope = (source.command() == null ? call : source.command().sql()).getScope().orElseThrow();
        ReadValue receiver = repositories.shared(scope).or(() -> ReadValue.of(scope, summary)).orElse(null);
        if (receiver == null) {
            return List.of();
        }
        ReadConditions conditions = ReadConditions.at(call, naming(summary));
        if (!conditions.possible()) {
            return List.of();
        }
        if (source.command() != null) {
            return ClientReads.at(call, source, receiver, summary, conditions);
        }
        List<ReadValue> arguments = ReadArguments.of(call, source.firstArgument(), summary);
        return arguments == null ? List.of() : List.of(direct(call, source, receiver, arguments, conditions));
    }

    public static ReadUse direct(MethodCallExpr call, ReadSource source, ReadValue receiver, List<ReadValue> arguments,
                                 ReadConditions conditions) {
        Key key = new Key(source.key(), receiver, arguments);
        return new ReadUse(key, source, conditions, call, ReadConditions.ALWAYS, ReadConditions.ALWAYS);
    }

    public static Function<Expression, Optional<String>> naming(MethodDeclaration summary) {
        return expression -> ReadValue.of(expression, summary).map(ReadValue::root);
    }

    public Optional<ReadUse> bind(MethodCallExpr call, MethodDeclaration target, MethodDeclaration summary,
                                  ReadConditions outer) {
        ReadValue receiver = key.receiver().bind(call, summary).orElse(null);
        if (receiver == null) {
            return Optional.empty();
        }
        List<ReadValue> arguments = new ArrayList<>();
        for (ReadValue argument : key.arguments()) {
            ReadValue value = argument.bind(call, summary).orElse(null);
            if (value == null) {
                return Optional.empty();
            }
            arguments.add(value);
        }
        ReadConditions bound = conditions.bind(call, naming(summary)).and(outer);
        if (!bound.possible()) {
            return Optional.empty();
        }
        boolean separate = source.identityLookup() && (TransactionScopes.leavesTransaction(call, target)
                || !TransactionFacts.namedManager(target).isBlank() || ReadChanges.invalidatesContext(target));
        return Optional.of(new ReadUse(new Key(source.key(), receiver, arguments),
                separate ? source.separateContext() : source, bound, origin,
                before.bind(call, naming(summary)), after.bind(call, naming(summary))));
    }

    public ReadUse withConditionalCache() {
        return new ReadUse(key, source.conditional(), conditions, origin, before, after);
    }

    public ReadUse between(ReadConditions earlier, ReadConditions later) {
        if (earlier == ReadConditions.ALWAYS && later == ReadConditions.ALWAYS) {
            return this;
        }
        return new ReadUse(key, source, conditions, origin, before.and(earlier), after.and(later));
    }

    public ReadUse alternative(ReadUse other) {
        return new ReadUse(key, other.source.identityLookup() ? source : source.separateContext(),
                conditions.alternative(other.conditions), origin,
                before.alternative(other.before), after.alternative(other.after));
    }
}
