package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Путь к коллекции через чтение полей. Имя getX само по себе не доказывает, что значения не вычисляются заново. */
public record CollectionProperty(Node owner, List<Node> path) {
    private static final int MAX_LINKS = 8;

    public static CollectionProperty read(Expression source) {
        Expression current = Nodes.unwrap(source);
        List<Expression> members = new ArrayList<>();
        for (int step = 0; step < MAX_LINKS; step++) {
            if (current instanceof MethodCallExpr call && call.getArguments().isEmpty() && call.getScope().isPresent()) {
                members.add(call);
                current = Nodes.unwrap(call.getScope().get());
            } else if (current instanceof FieldAccessExpr field && !field.getScope().isThisExpr()) {
                members.add(field);
                current = Nodes.unwrap(field.getScope());
            } else {
                VariableDeclarator alias = LocalTypes.stableLocal(current).orElse(null);
                Expression value = alias == null ? null : alias.getInitializer().map(Nodes::unwrap).orElse(null);
                if (value == null || !value.isNameExpr() && !value.isFieldAccessExpr()
                        && !(value.isMethodCallExpr() && members.isEmpty())) {
                    break;
                }
                current = value;
            }
        }
        if (members.isEmpty()) {
            return null;
        }
        Node root = current.isThisExpr() ? current.findAncestor(TypeDeclaration.class).orElse(null)
                : LocalTypes.findDeclaration(current).orElse(null);
        if (root == null) {
            return null;
        }
        Collections.reverse(members);
        Node target = root;
        List<Node> fields = new ArrayList<>(members.size());
        for (Expression member : members) {
            TypeDeclaration<?> owner = ownerType(target);
            if (owner == null) {
                return null;
            }
            target = field(owner, member);
            if (target == null) {
                return null;
            }
            fields.add(target);
        }
        if (root instanceof TypeDeclaration<?>) {
            root = fields.removeFirst();
        }
        return new CollectionProperty(root, List.copyOf(fields));
    }

    public static TypeDeclaration<?> ownerType(Node target) {
        if (target instanceof TypeDeclaration<?> type) {
            return type;
        }
        Type declared = type(target);
        String name = declared != null && declared.isClassOrInterfaceType()
                ? declared.asClassOrInterfaceType().getNameWithScope() : LocalTypes.declaredType(target).orElse("");
        return name.isEmpty() ? null : ProjectDeclarations.of(target).find(name, target).orElse(null);
    }

    public static Node field(TypeDeclaration<?> owner, Expression member) {
        Node declared = direct(owner, member);
        if (declared != null || declares(owner, member)) {
            return declared;
        }
        for (TypeDeclaration<?> parent : ProjectDeclarations.of(owner).ancestors(owner)) {
            Node inherited = direct(parent, member);
            if (inherited != null || declares(parent, member)) {
                return inherited;
            }
        }
        return null;
    }

    /** Переопределённый геттер может возвращать фильтр или копию, даже если его предок читает поле. */
    public static boolean declares(TypeDeclaration<?> owner, Expression member) {
        return member instanceof MethodCallExpr call && DeclaredMembers.of(owner).methods(call.getNameAsString()).stream()
                .anyMatch(method -> method.getParameters().isEmpty());
    }

    public static Node direct(TypeDeclaration<?> owner, Expression member) {
        String name;
        if (member instanceof FieldAccessExpr field) {
            name = field.getNameAsString();
        } else {
            MethodCallExpr call = member.asMethodCallExpr();
            String method = call.getNameAsString();
            MethodDeclaration declared = DeclaredMembers.of(owner).methods(method).stream()
                    .filter(candidate -> candidate.getParameters().isEmpty()).findFirst().orElse(null);
            PersistenceAccessors.Access access = declared == null
                    ? PersistenceAccessors.generated(owner, method, 0).orElse(null)
                    : PersistenceAccessors.describe(declared).orElse(null);
            if (access == null || access.action() != PersistenceAccessors.Action.READ) {
                return null;
            }
            name = access.field();
        }
        if (owner instanceof RecordDeclaration record) {
            return record.getParameters().stream().filter(parameter -> parameter.getNameAsString().equals(name))
                    .findFirst().orElse(null);
        }
        return DeclaredMembers.of(owner).field(name)
                .filter(variable -> variable.getParentNode().orElse(null) instanceof FieldDeclaration declaration
                        && !declaration.isStatic() && !declaration.isVolatile())
                .orElse(null);
    }

    public static Type type(Node target) {
        if (target instanceof Parameter parameter) {
            return parameter.getType();
        }
        return target instanceof VariableDeclarator variable ? variable.getType() : null;
    }

    public static String name(Node target) {
        return target instanceof VariableDeclarator variable ? variable.getNameAsString()
                : ((Parameter) target).getNameAsString();
    }

    public Node declaration() {
        return path.isEmpty() ? owner : path.getLast();
    }

    public Type type() {
        return type(declaration());
    }

    public static boolean isCollection(Expression source) {
        CollectionProperty property = read(source);
        return property != null && LinearSources.collectionType(property.type());
    }

    public static boolean isList(Expression source) {
        CollectionProperty property = read(source);
        return property != null && LinearSources.listType(property.type());
    }

    public CollectionProperty on(Node holder) {
        return new CollectionProperty(holder, path);
    }
}
