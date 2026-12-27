package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import ru.akvine.zond.rules.exceptions.NumericValidationPaths.Origin;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LombokAccessors;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

/** Условия, при которых два чтения одного строкового поля действительно возвращают тот же текст. */
public final class NumericReadStability {
    private static final int MAX_ALIASES = 12;
    private final ProjectClasses classes;

    public NumericReadStability(ProjectClasses classes) {
        this.classes = classes;
    }

    public boolean recordAccessor(MethodCallExpr call) {
        if (!call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(call.getScope().get()).orElse(null);
        return owner(declared) instanceof RecordDeclaration record && record.getParameters().stream()
                .anyMatch(component -> component.getNameAsString().equals(call.getNameAsString()));
    }

    public boolean preserved(Origin origin, MethodCallExpr first, MethodCallExpr last) {
        if (!origin.unchanged()) {
            return false;
        }
        if (origin.steps().contains("element")) {
            return preservedRows(origin, first, last);
        }
        int textFrom = 0;
        if (LocalTypes.declaredType(origin.root()).filter("String"::equals).isEmpty()) {
            TypeDeclaration<?> dto = owner(origin.root());
            if (dto == null || origin.steps().isEmpty() || !plainString(dto, origin.steps().getFirst())
                    || !readOnly(dto, origin.root(), first, last)) {
                return false;
            }
            textFrom = 1;
        }
        for (int i = textFrom; i < origin.steps().size(); i++) {
            String step = origin.steps().get(i);
            if (!step.contains("[") && !step.startsWith("index:")) {
                return false;
            }
        }
        return true;
    }

    private boolean preservedRows(Origin origin, MethodCallExpr first, MethodCallExpr last) {
        List<String> steps = origin.steps();
        TypeDeclaration<?> dto = owner(origin.root());
        if (dto == null || steps.size() != 4 || !steps.get(1).equals("element") || !steps.get(2).startsWith("cast:")) {
            return false;
        }
        Type rows = readType(dto, steps.getFirst());
        ClassOrInterfaceDeclaration row = classes.find(steps.get(2).substring("cast:".length())).orElse(null);
        if (row == null || !plainString(row, steps.getLast()) || rows == null || !LocalTypes.typeName(rows).equals("List")) {
            return false;
        }
        if (first != null && last != null) {
            return readOnly(dto, origin.root(), first, last);
        }
        MethodCallExpr site = first == null ? last : first;
        NumericRowIteration iteration = NumericRowIteration.of(site, row, classes);
        if (iteration == null || !readOnly(dto, origin.root(), first, last, iteration.loop())) {
            return false;
        }
        if (first != null) {
            return Nodes.enclosingCallable(first).orElse(null) instanceof MethodDeclaration method
                    && iteration.covers(first, method, row, classes);
        }
        VariableDeclarator item = iteration.rowVariable();
        return item != null && LocalTypes.typeName(item.getType()).equals(row.getNameAsString())
                && readOnly(row, item, null, null);
    }

    private TypeDeclaration<?> owner(Node root) {
        Type type = root instanceof Parameter parameter ? parameter.getType()
                : root instanceof VariableDeclarator variable ? variable.getType() : null;
        return type != null && type.isClassOrInterfaceType()
                ? classes.resolveType(type.asClassOrInterfaceType()).orElse(null) : null;
    }

    private boolean plainString(TypeDeclaration<?> dto, String getter) {
        if (dto instanceof ClassOrInterfaceDeclaration type
                && (type.isInterface() || !classes.subclasses(type).isEmpty())) {
            return false;
        }
        Type value = readType(dto, getter);
        return value != null && LocalTypes.typeName(value).equals("String") && !value.isArrayType();
    }

    private Type readType(TypeDeclaration<?> dto, String getter) {
        return readType(dto, getter, 0);
    }

    private Type readType(TypeDeclaration<?> dto, String getter, int depth) {
        List<MethodDeclaration> methods = DeclaredMembers.of(dto).methods(getter).stream()
                .filter(method -> method.getParameters().isEmpty()).toList();
        if (!methods.isEmpty()) {
            return methods.size() == 1 ? returnedField(dto, methods.getFirst()) : null;
        }
        if (dto instanceof RecordDeclaration record) {
            return record.getParameters().stream().filter(p -> p.getNameAsString().equals(getter))
                    .map(Parameter::getType).findFirst().orElse(null);
        }
        Type generated = LombokAccessors.of(dto).getter(getter).orElse(null);
        if (generated != null || depth >= MAX_ALIASES || !(dto instanceof ClassOrInterfaceDeclaration type)) {
            return generated;
        }
        return classes.parent(type).map(parent -> readType(parent, getter, depth + 1)).orElse(null);
    }

    private Type returnedField(TypeDeclaration<?> dto, MethodDeclaration method) {
        if (method.isStatic() || method.getBody().isEmpty() || method.getBody().get().getStatements().size() != 1) {
            return null;
        }
        Statement only = method.getBody().get().getStatement(0);
        Expression value = only.isReturnStmt() ? only.asReturnStmt().getExpression().map(Nodes::unwrap).orElse(null) : null;
        String name = value instanceof FieldAccessExpr field && field.getScope().isThisExpr() ? field.getNameAsString()
                : value instanceof NameExpr simple ? simple.getNameAsString() : null;
        return name == null ? null : DeclaredMembers.of(dto).field(name)
                .filter(field -> field.getParentNode().orElse(null) instanceof FieldDeclaration declared && !declared.isStatic())
                .map(VariableDeclarator::getType).orElse(null);
    }

    private boolean readOnly(TypeDeclaration<?> dto, Node root, MethodCallExpr first, MethodCallExpr last) {
        return readOnly(dto, root, first, last, null);
    }

    private boolean readOnly(TypeDeclaration<?> dto, Node root, MethodCallExpr first, MethodCallExpr last, MethodCallExpr loop) {
        Node boundary = Nodes.enclosingCallable(root).orElse(null);
        if (boundary == null) {
            return false;
        }
        List<NameExpr> uses = boundary.findAll(NameExpr.class);
        Set<Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Node> pending = new ArrayDeque<>();
        pending.add(root);
        while (!pending.isEmpty()) {
            Node alias = pending.removeFirst();
            if (!seen.add(alias)) {
                continue;
            }
            if (seen.size() > MAX_ALIASES || ConstantValues.isReassigned(alias)) {
                return false;
            }
            for (NameExpr use : uses) {
                if (last != null && Evidence.before(last, use) && !Nodes.isInside(use, last)) {
                    continue;
                }
                if (LocalTypes.findDeclaration(use).orElse(null) != alias) {
                    continue;
                }
                Node parent = use.getParentNode().orElse(null);
                if (parent instanceof VariableDeclarator variable && variable.getInitializer().orElse(null) == use) {
                    pending.add(variable);
                } else if (!(parent instanceof MethodCallExpr call) || !safeCall(dto, use, call, first, last, loop)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean safeCall(TypeDeclaration<?> dto, NameExpr use, MethodCallExpr call,
                             MethodCallExpr first, MethodCallExpr last, MethodCallExpr loop) {
        if (call.getScope().orElse(null) == use) {
            Type value = call.getArguments().isEmpty() ? readType(dto, call.getNameAsString()) : null;
            return value != null && (!LocalTypes.typeName(value).equals("List") || NumericRowIteration.readsList(call, loop));
        }
        if (call == first || call == last) {
            return true;
        }
        if (call.getArguments().isEmpty() || call.getArgument(0) != use || call.getScope().isEmpty()) {
            return false;
        }
        return switch (call.getNameAsString()) {
            case "checkNotNull" -> MethodCalls.isStaticCallOn(call, "com.google.common.base.Preconditions");
            case "requireNonNull" -> MethodCalls.isStaticCallOn(call, "java.util.Objects");
            case "notNull" -> isNullAssertion(call);
            default -> false;
        };
    }

    private boolean isNullAssertion(MethodCallExpr call) {
        Expression receiver = call.getScope().orElseThrow();
        if (!receiver.isNameExpr() || !receiver.asNameExpr().getNameAsString().equals("Assert")
                || LocalTypes.findDeclaration(receiver).isPresent() || classes.isDeclared("Assert")) {
            return false;
        }
        // Отдельный вызов Assert.notNull(dto, "сообщение") импортированной библиотеки считаем предусловием.
        return call.getArguments().size() == 2 && call.getArgument(1).isStringLiteralExpr()
                && call.getParentNode().orElse(null) instanceof ExpressionStmt
                && call.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> !item.isStatic() && item.getNameAsString().endsWith(".Assert"));
    }

    /** split даёт изменяемый массив. Любая запись или передача наружу лишает нас доказательства. */
    public static boolean arrayOnlyRead(VariableDeclarator variable) {
        Node boundary = Nodes.enclosingCallable(variable).orElse(null);
        if (boundary == null) {
            return false;
        }
        for (NameExpr name : boundary.findAll(NameExpr.class)) {
            if (!name.getNameAsString().equals(variable.getNameAsString())
                    || LocalTypes.findDeclaration(name).orElse(null) != variable) {
                continue;
            }
            Node parent = name.getParentNode().orElse(null);
            if (parent instanceof FieldAccessExpr access && access.getNameAsString().equals("length")) {
                continue;
            }
            if (!(parent instanceof ArrayAccessExpr element) || element.getName() != name
                    || element.getParentNode().orElse(null) instanceof AssignExpr write && write.getTarget() == element) {
                return false;
            }
        }
        return true;
    }
}
