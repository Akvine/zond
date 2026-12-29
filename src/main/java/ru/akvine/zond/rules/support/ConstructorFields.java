package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Каким аргументом задано поле после нормального выхода из простого конструктора. */
public final class ConstructorFields {
    private static final int MAX_DELEGATION = 6;
    private static final int LITERAL = -1;
    private final Map<ObjectCreationExpr, Map<String, Integer>> cache = new IdentityHashMap<>();
    private final PersistenceAccessors accessors;

    public ConstructorFields(PersistenceAccessors accessors) {
        this.accessors = accessors;
    }

    public Map<String, Integer> of(ObjectCreationExpr creation, TypeDeclaration<?> owner) {
        return cache.computeIfAbsent(creation, ignored -> bindings(owner, creation.getArguments(), 0).orElse(Map.of()));
    }

    public Optional<Map<String, Integer>> bindings(TypeDeclaration<?> owner, List<Expression> args, int depth) {
        if (depth > MAX_DELEGATION || owner.getMembers().stream()
                .anyMatch(member -> member.isInitializerDeclaration() && !member.asInitializerDeclaration().isStatic())) {
            return Optional.empty();
        }
        List<ConstructorDeclaration> candidates = owner.getConstructors().stream()
                .filter(constructor -> ReturnContracts.accepts(constructor, args.size())).toList();
        if (candidates.isEmpty()) {
            return owner instanceof RecordDeclaration record ? record(record, args.size()) : lombok(owner, args.size());
        }
        ConstructorDeclaration constructor = ConstructorSelection.choose(candidates, args).orElse(null);
        if (constructor == null) {
            return Optional.empty();
        }
        Map<String, Integer> input = positions(constructor.getParameters());
        Map<String, Integer> fields = new LinkedHashMap<>();
        for (Statement statement : constructor.getBody().getStatements()) {
            if (statement.isEmptyStmt()) {
                continue;
            }
            if (statement instanceof ExplicitConstructorInvocationStmt delegation && delegation.isThis()) {
                if (!delegate(owner, delegation.getArguments(), depth, input, fields)) {
                    return Optional.empty();
                }
            } else if (statement.isExpressionStmt()) {
                if (!assign(owner, statement.asExpressionStmt().getExpression(), input, fields)) {
                    return Optional.empty();
                }
            } else {
                return Optional.empty();
            }
        }
        return Optional.of(Map.copyOf(fields));
    }

    private boolean delegate(TypeDeclaration<?> owner, List<Expression> args, int depth, Map<String, Integer> input,
                             Map<String, Integer> fields) {
        Optional<Map<String, Integer>> forwarded = bindings(owner, args, depth + 1);
        if (forwarded.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, Integer> binding : forwarded.get().entrySet()) {
            if (binding.getValue() == LITERAL) {
                fields.put(binding.getKey(), LITERAL);
                continue;
            }
            Optional<Integer> source = source(args.get(binding.getValue()), input);
            if (source.isEmpty()) {
                return false;
            }
            fields.put(binding.getKey(), source.get());
        }
        return true;
    }

    private boolean assign(TypeDeclaration<?> owner, Expression expression, Map<String, Integer> input,
                           Map<String, Integer> fields) {
        if (expression instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            Optional<Integer> value = source(assignment.getValue(), input);
            Expression target = Nodes.unwrap(assignment.getTarget());
            if (value.isPresent() && target.isNameExpr() && input.containsKey(target.asNameExpr().getNameAsString())) {
                // Параметр может затенять поле. Следующие чтения получают уже присвоенное ему значение.
                input.put(target.asNameExpr().getNameAsString(), value.get());
                return true;
            }
            Optional<String> field = PersistenceAccessors.field(target);
            if (value.isPresent() && field.isPresent()) {
                fields.put(field.get(), value.get());
                return true;
            }
        } else if (expression instanceof MethodCallExpr call) {
            if (guard(call)) {
                return source(call, input).isPresent();
            }
            if (call.getArguments().size() == 1 && (call.getScope().isEmpty() || call.getScope().get().isThisExpr())) {
                Optional<Integer> value = source(call.getArgument(0), input);
                Optional<String> field = setter(owner, call);
                if (field.isPresent() && value.isPresent()) {
                    fields.put(field.get(), value.get());
                    return true;
                }
            }
        }
        return false;
    }

    private Optional<String> setter(TypeDeclaration<?> owner, MethodCallExpr call) {
        Optional<PersistenceAccessors.Access> effect = accessors.resolve(call, owner);
        return effect.filter(access -> access.action() == PersistenceAccessors.Action.WRITE)
                .map(PersistenceAccessors.Access::field);
    }

    private static Optional<Map<String, Integer>> record(RecordDeclaration record, int arity) {
        if (record.getParameters().size() != arity) {
            return Optional.empty();
        }
        Map<String, Integer> fields = positions(record.getParameters());
        for (CompactConstructorDeclaration constructor : record.getCompactConstructors()) {
            for (Statement statement : constructor.getBody().getStatements()) {
                if (!statement.isExpressionStmt()) {
                    return Optional.empty();
                }
                Expression expression = statement.asExpressionStmt().getExpression();
                if (expression instanceof MethodCallExpr call && guard(call) && source(call, fields).isPresent()) {
                    continue;
                }
                if (expression instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                        && assignment.getTarget().isNameExpr()) {
                    Optional<Integer> from = source(assignment.getValue(), fields);
                    String name = assignment.getTarget().asNameExpr().getNameAsString();
                    if (from.isPresent() && fields.containsKey(name)) {
                        fields.put(name, from.get());
                        continue;
                    }
                }
                return Optional.empty();
            }
        }
        return Optional.of(Map.copyOf(fields));
    }

    private static Optional<Map<String, Integer>> lombok(TypeDeclaration<?> owner, int arity) {
        boolean implicit = owner.getConstructors().isEmpty();
        boolean immutable = implicit && LombokAccessors.has(owner, "Value");
        boolean all = immutable || LombokAccessors.has(owner, "AllArgsConstructor");
        boolean required = implicit && LombokAccessors.has(owner, "Data")
                || LombokAccessors.has(owner, "RequiredArgsConstructor");
        if (!all && !required) {
            return Optional.empty();
        }
        List<String> members = new ArrayList<>();
        List<String> mandatory = new ArrayList<>();
        for (FieldDeclaration field : owner.getFields()) {
            if (field.isStatic()) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                String name = variable.getNameAsString();
                if (name.startsWith("$")) {
                    continue;
                }
                if (variable.getInitializer().isEmpty() || !field.isFinal() && !immutable) {
                    members.add(name);
                }
                if (variable.getInitializer().isEmpty() && (field.isFinal() || LombokAccessors.has(field, "NonNull"))) {
                    mandatory.add(name);
                }
            }
        }
        if (all && members.size() == arity) {
            return Optional.of(index(members));
        }
        if (required && mandatory.size() == arity) {
            return Optional.of(index(mandatory));
        }
        return Optional.empty();
    }

    private static Map<String, Integer> positions(List<Parameter> parameters) {
        return index(parameters.stream().map(Parameter::getNameAsString).toList());
    }

    private static Map<String, Integer> index(List<String> names) {
        Map<String, Integer> result = new HashMap<>();
        for (int i = 0; i < names.size(); i++) {
            result.put(names.get(i), i);
        }
        return result;
    }

    private static Optional<Integer> source(Expression value, Map<String, Integer> input) {
        Expression unwrapped = Nodes.unwrap(value);
        if (unwrapped instanceof MethodCallExpr call && guard(call)) {
            unwrapped = Nodes.unwrap(call.getArgument(0));
        }
        if (unwrapped instanceof MethodCallExpr factory && LibrarySymbols.on(factory, "java.util.Optional")
                && (factory.getNameAsString().equals("empty") && factory.getArguments().isEmpty()
                || (factory.getNameAsString().equals("of") || factory.getNameAsString().equals("ofNullable"))
                && factory.getArguments().size() == 1 && factory.getArgument(0).isLiteralExpr())) {
            return Optional.of(LITERAL);
        }
        if (unwrapped.isLiteralExpr()) {
            return Optional.of(LITERAL);
        }
        return unwrapped.isNameExpr() ? Optional.ofNullable(input.get(unwrapped.asNameExpr().getNameAsString()))
                : Optional.empty();
    }

    private static boolean guard(MethodCallExpr call) {
        return call.getNameAsString().equals("requireNonNull") && !call.getArguments().isEmpty()
                && (call.getArguments().size() == 1 || call.getArguments().size() == 2
                && call.getArgument(1).findFirst(AssignExpr.class).isEmpty()
                && call.getArgument(1).findFirst(UnaryExpr.class, ReachingDefinitions::isUpdate).isEmpty())
                && MethodCalls.isStaticCallOn(call, "java.util.Objects");
    }
}
