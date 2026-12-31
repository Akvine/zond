package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.performance.ReadConditions;
import ru.akvine.zond.rules.performance.ReadValue;
import ru.akvine.zond.rules.support.CollectionProperty;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ConstructorFields;
import ru.akvine.zond.rules.support.ElementTypes;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PersistenceAccessors;
import ru.akvine.zond.rules.support.Types;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Два алиаса одной коллекции имеют общий корень. Копии, разные представления карты и разные поля различаются. */
public record AggregateInput(ReadValue key, Expression root) {
    private static final String REVERSED = ".reversed()";
    private static final Set<String> WRAPPERS = Set.of("unmodifiableCollection", "unmodifiableList", "unmodifiableSet",
            "checkedList", "checkedSet", "synchronizedList", "synchronizedSet", "checkedCollection",
            "synchronizedCollection", "unmodifiableSortedSet", "unmodifiableNavigableSet");
    private static final Set<String> VIEWS = Set.of("values", "entrySet", "keySet", "navigableKeySet");

    public static AggregateInput resolve(Expression value, LocalDefinitions definitions) {
        Expression current = Nodes.unwrap(value);
        String path = "";
        for (int step = 0; step < 16; step++) {
            if (current instanceof MethodCallExpr call) {
                if (wrapper(call)) {
                    current = Nodes.unwrap(call.getArgument(0));
                    continue;
                }
                if (accessor(call)) {
                    Expression valueAtCreation = recordArgument(call);
                    if (valueAtCreation != null) {
                        current = Nodes.unwrap(valueAtCreation);
                        continue;
                    }
                    path = "." + call.getNameAsString() + "()" + path;
                    current = Nodes.unwrap(call.getScope().orElseThrow());
                    continue;
                }
                return null;
            }
            if (current.isNameExpr()) {
                List<Expression> choices = definitions.alternatives(current);
                if (choices.size() > 1) {
                    return null;
                }
                if (choices.size() == 1) {
                    Expression initial = Nodes.unwrap(choices.getFirst());
                    if (initial.isNameExpr() || initial.isFieldAccessExpr()
                            || initial instanceof MethodCallExpr call && (wrapper(call) || accessor(call))) {
                        current = initial;
                        continue;
                    }
                    if (LocalTypes.findDeclaration(current).filter(ConstantValues::isReassigned).isPresent()) {
                        ReadValue version = ReadValue.local(current.asNameExpr().getNameAsString(), initial);
                        return new AggregateInput(version.member(path), current);
                    }
                }
            }
            ReadValue key = ReadValue.of(current, null).orElse(null);
            return key == null || key.root().startsWith("=") ? null : new AggregateInput(key.member(path), current);
        }
        return null;
    }

    public static boolean wrapper(MethodCallExpr call) {
        if (call.getNameAsString().equals("asList") && call.getArguments().size() == 1
                && LibrarySymbols.on(call, "java.util.Arrays")) {
            return referenceArray(call.getArgument(0));
        }
        return !call.getArguments().isEmpty() && WRAPPERS.contains(call.getNameAsString())
                && LibrarySymbols.on(call, "java.util.Collections");
    }

    public static boolean referenceArray(Expression argument) {
        return LibraryTypes.declared(argument).filter(type -> type.isArrayType()
                && !type.asArrayType().getComponentType().isPrimitiveType()).isPresent();
    }

    public static boolean accessor(MethodCallExpr call) {
        if (!call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return false;
        }
        Expression scope = call.getScope().get();
        if (call.getNameAsString().equals("reversed")) {
            return LinearSources.isList(scope) || CollectionProperty.isList(scope);
        }
        if (VIEWS.contains(call.getNameAsString())) {
            return true;
        }
        RecordDeclaration record = recordOwner(scope);
        return record == null ? ReadValue.isAccessor(call) : CollectionProperty.direct(record, call) != null;
    }

    /** Работает и с исходниками, загруженными без решателя типов. */
    public static RecordDeclaration recordOwner(Expression scope) {
        Node declared = LocalTypes.findDeclaration(scope).map(CollectionProperty::ownerType).orElse(null);
        if (declared == null) {
            declared = Types.projectType(scope).orElse(null);
        }
        return declared instanceof RecordDeclaration record ? record : null;
    }

    /** Запоминаем аргумент в точке создания. Компактный конструктор может сохранить защитную копию. */
    public static Expression recordArgument(MethodCallExpr call) {
        Expression receiver = call.getScope().orElse(null);
        if (receiver == null || !call.getArguments().isEmpty()
                || !(LocalTypes.initialExpression(receiver) instanceof ObjectCreationExpr created)) {
            return null;
        }
        RecordDeclaration record = recordOwner(receiver);
        if (record == null || !(CollectionProperty.direct(record, call) instanceof Parameter component)) {
            return null;
        }
        ConstructorFields constructors = new ConstructorFields(new PersistenceAccessors());
        int index = constructors.bindings(record, created.getArguments(), 0).orElse(Map.of())
                .getOrDefault(component.getNameAsString(), -1);
        return index >= 0 && index < created.getArguments().size() ? created.getArgument(index) : null;
    }

    /** Для полного прохода список и его обратное представление читают одни элементы. */
    public ReadValue backing() {
        String path = key.path();
        while (path.endsWith(REVERSED)) {
            path = path.substring(0, path.length() - REVERSED.length());
        }
        return path.equals(key.path()) ? key : new ReadValue(key.root(), path);
    }

    public boolean immutableRows() {
        Type type = ElementTypes.listElement(root).orElse(null);
        if (type == null || !type.isClassOrInterfaceType()) {
            return false;
        }
        String name = type.asClassOrInterfaceType().getNameWithScope();
        return ProjectDeclarations.of(type).find(name, type).orElse(null) instanceof RecordDeclaration record
                && record.getParameters().stream().allMatch(component -> component.getType().isPrimitiveType()
                || LibraryTypes.isType(component.getType(), "java.lang.String"));
    }

    /** При слиянии веток с новым значением параметра исходный объект доступен только на пути без замены. */
    public ReadConditions original(Node owner, LocalDefinitions definitions) {
        if (!(root instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter parameter)
                || !ConstantValues.isReassigned(parameter)) {
            return ReadConditions.ALWAYS;
        }
        Set<Node> versions = definitions.reaching(name);
        if (versions.size() < 2) {
            return ReadConditions.ALWAYS;
        }
        ReadConditions guard = ReadConditions.ALWAYS;
        for (Node version : versions) {
            if (version instanceof AssignExpr assignment && LocalDefinitions.sameTarget(assignment, parameter)) {
                guard = guard.and(AggregateMutations.conditions(assignment, owner).withoutWrite());
            }
        }
        return guard;
    }

    public int parameter(MethodDeclaration owner) {
        Node declaration = LocalTypes.findDeclaration(root).orElse(null);
        if (declaration instanceof Parameter parameter && !ConstantValues.isReassigned(parameter)) {
            for (int index = 0; index < owner.getParameters().size(); index++) {
                if (owner.getParameter(index) == parameter && !parameter.isVarArgs()) {
                    return index;
                }
            }
        }
        return -1;
    }

    public AggregateInput bind(Expression argument, LocalDefinitions definitions) {
        AggregateInput bound = resolve(argument, definitions);
        return bound == null ? null : new AggregateInput(bound.key().member(key.path()), bound.root());
    }

    public String label() {
        return key.label().orElseGet(() -> root.isNameExpr() ? root.asNameExpr().getNameAsString()
                : root.isFieldAccessExpr() ? root.asFieldAccessExpr().getNameAsString() : "коллекции");
    }
}
