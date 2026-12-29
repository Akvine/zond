package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstructorFields;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PersistenceAccessors;
import ru.akvine.zond.rules.support.PropertyAccess;
import ru.akvine.zond.rules.support.ProtectedProperties.Assigned;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.Origin.MODEL;

/** Места записи чувствительных полей. Индекс имён служит только для быстрого отсева неподходящих вызовов. */
public final class PropertyAssignments {
    private final Map<TypeDeclaration<?>, Map<String, Assigned>> values = new IdentityHashMap<>();
    private final Set<String> names = new HashSet<>();
    private final Set<String> types = new HashSet<>();
    private final Map<String, Boolean> labels = new HashMap<>();
    private final ConstructorFields constructors = new ConstructorFields(new PersistenceAccessors());

    public Map<TypeDeclaration<?>, Map<String, Assigned>> collect(List<SourceFile> sources) {
        for (SourceFile source : sources) {
            for (TypeDeclaration<?> owner : source.nodesOf(TypeDeclaration.class)) {
                if (owner instanceof RecordDeclaration record) {
                    for (Parameter component : record.getParameters()) {
                        register(owner, component.getNameAsString(), component);
                    }
                }
                for (FieldDeclaration field : owner.getFields()) {
                    if (field.isStatic()) {
                        continue;
                    }
                    for (VariableDeclarator variable : field.getVariables()) {
                        register(owner, variable.getNameAsString(), variable);
                    }
                }
            }
        }
        if (names.isEmpty()) {
            return values;
        }
        for (SourceFile source : sources) {
            source.nodesOf(MethodCallExpr.class).forEach(this::invocation);
            source.nodesOf(AssignExpr.class).forEach(this::assignment);
            source.nodesOf(ObjectCreationExpr.class).forEach(this::construction);
        }
        new ExternalProperties(values).apply(sources);
        return values;
    }

    public void register(TypeDeclaration<?> owner, String name, Node field) {
        if (!labels.computeIfAbsent(name, key -> DiagnosticLabels.key(key, MODEL).disclosed())
                && !DiagnosticSources.annotation(field).disclosed()) {
            return;
        }
        names.add(name);
        types.add(owner.getNameAsString());
        values.computeIfAbsent(owner, ignored -> new HashMap<>()).put(name, Assigned.UNKNOWN);
        if (field instanceof VariableDeclarator variable && !TestClasses.isInside(field)) {
            variable.getInitializer().ifPresent(value -> record(owner, name, value));
        }
    }

    public void record(TypeDeclaration<?> owner, String name, Expression input) {
        Map<String, Assigned> fields = values.get(owner);
        if (fields == null || !fields.containsKey(name) || fields.get(name) == Assigned.PLAIN) {
            return;
        }
        Assigned result = new ProtectionProof().classify(input);
        fields.put(name, ProtectionProof.combine(fields.get(name), result));
    }

    public void construction(ObjectCreationExpr creation) {
        if (creation.getArguments().isEmpty() || !types.contains(creation.getType().getNameAsString())
                || TestClasses.isInside(creation)) {
            return;
        }
        TypeDeclaration<?> owner = DiagnosticMethods.owner(creation).orElse(null);
        if (owner == null || !values.containsKey(owner)) {
            return;
        }
        constructors.of(creation, owner).forEach((name, position) -> {
            if (position >= 0 && position < creation.getArguments().size()) {
                record(owner, name, creation.getArgument(position));
            }
        });
    }

    public void assignment(AssignExpr write) {
        Expression target = Nodes.unwrap(write.getTarget());
        String name = MethodCalls.receiverName(target);
        if (!names.contains(name) || TestClasses.isInside(write)) {
            return;
        }
        TypeDeclaration<?> owner;
        if (target.isFieldAccessExpr()) {
            owner = DiagnosticMethods.owner(target.asFieldAccessExpr().getScope()).orElse(null);
        } else if (target.isNameExpr()) {
            Node declaration = LocalTypes.findDeclaration(target).orElse(null);
            if (!(declaration instanceof VariableDeclarator variable)
                    || !(variable.getParentNode().orElse(null) instanceof FieldDeclaration)) {
                return;
            }
            owner = DiagnosticMethods.enclosing(variable).orElse(null);
        } else {
            return;
        }
        if (owner == null || forwarding(write, name)) {
            return;
        }
        record(owner, name, write.getValue());
    }

    /** Перенос аргумента в поле учитывается один раз по фактическим аргументам в точках вызова. */
    public static boolean forwarding(AssignExpr write, String property) {
        Expression source = Nodes.unwrap(write.getValue());
        if (source instanceof MethodCallExpr call && ProtectionProof.requireNonNull(call)) {
            source = Nodes.unwrap(call.getArgument(0));
        }
        if (!source.isNameExpr() || !(LocalTypes.findDeclaration(source).orElse(null) instanceof Parameter parameter)) {
            return false;
        }
        Node declared = parameter.getParentNode().orElse(null);
        if (declared != Nodes.enclosingCallable(write).orElse(null)) {
            return false;
        }
        Expression target = write.getTarget();
        if (target.isFieldAccessExpr() && !target.asFieldAccessExpr().getScope().isThisExpr()) {
            return false;
        }
        return declared instanceof ConstructorDeclaration || declared instanceof MethodDeclaration method
                && method.getParameters().size() == 1
                && PropertyAccess.writtenProperty(method.getNameAsString()).equals(property);
    }

    public void invocation(MethodCallExpr call) {
        if (call.getArguments().size() != 1) {
            return;
        }
        String property = PropertyAccess.writtenProperty(call.getNameAsString());
        if (!names.contains(property) || TestClasses.isInside(call)) {
            return;
        }
        Expression scope = call.getScope().orElse(null);
        TypeDeclaration<?> owner = scope == null ? DiagnosticMethods.enclosing(call).orElse(null) : receiver(scope);
        if (owner == null || !values.containsKey(owner)) {
            return;
        }
        List<MethodDeclaration> overloads = DeclaredMembers.of(owner).methods(call.getNameAsString());
        if (!overloads.isEmpty()) {
            MethodDeclaration method = MethodCalls.findCallee(call, overloads).orElse(null);
            if (method != null && method.getBody().isPresent() && !method.getBody().get().getStatements().isEmpty()) {
                AssignExpr assignment = InstanceValues.assignment(method.getBody().get().getStatement(0));
                if (assignment != null && DiagnosticLabels.name(assignment.getTarget()).equals(property)
                        && !forwarding(assignment, property)) {
                    // Сеттер сам преобразует аргумент. Выше будет проверено фактическое присваивание.
                    return;
                }
            }
        }
        record(owner, property, call.getArgument(0));
    }

    public static TypeDeclaration<?> receiver(Expression scope) {
        Expression current = Nodes.unwrap(scope);
        for (int step = 0; step < 64 && current instanceof MethodCallExpr call && call.getScope().isPresent(); step++) {
            Expression parent = Nodes.unwrap(call.getScope().get());
            if (call.getNameAsString().equals("builder") && call.getArguments().isEmpty()) {
                return ProjectDeclarations.of(parent).find(parent.toString(), parent).orElse(null);
            }
            current = parent;
        }
        if (current.isObjectCreationExpr()) {
            return DiagnosticMethods.owner(current).orElse(null);
        }
        return DiagnosticMethods.owner(scope).orElse(null);
    }
}
