package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Корень значения и путь от него. Литералы участвуют в сравнении, но не попадают в отчет. */
public record ReadValue(String root, String path) {
    private static final int MAX_DEPTH = 10;
    private static final Pattern GETTER = Pattern.compile("(get|is)[A-Z]\\w*");
    private static final Set<String> FACTORIES = Set.of("PageRequest", "Sort", "Pageable");

    public static Optional<ReadValue> of(Expression source, MethodDeclaration summary) {
        return resolve(Nodes.unwrap(source), summary, 0);
    }

    public static Optional<ReadValue> resolve(Expression value, MethodDeclaration summary, int depth) {
        if (depth >= MAX_DEPTH) {
            return Optional.empty();
        }
        if (value.isMethodCallExpr()) {
            MethodCallExpr call = value.asMethodCallExpr();
            String name = call.getNameAsString();
            if (call.getArguments().isEmpty() && call.getScope().isPresent() && isAccessor(call)) {
                return resolve(Nodes.unwrap(call.getScope().get()), summary, depth + 1)
                        .map(receiver -> receiver.member("." + name + "()"));
            }
            if (call.getScope().filter(Expression::isNameExpr)
                    .map(scope -> scope.asNameExpr().getNameAsString()).filter(FACTORIES::contains).isPresent()
                    && Evidence.named(call, "of", "by", "unsorted", "unpaged")
                    && call.getArguments().stream().allMatch(arg -> ConstantValues.evaluate(arg).isPresent())) {
                return Optional.of(new ReadValue("=" + call, ""));
            }
            return Optional.empty();
        }
        if (value.isFieldAccessExpr() && !value.asFieldAccessExpr().getScope().isThisExpr()) {
            String name = value.asFieldAccessExpr().getNameAsString();
            return resolve(Nodes.unwrap(value.asFieldAccessExpr().getScope()), summary, depth + 1)
                    .map(receiver -> receiver.member("." + name));
        }
        if (value.isClassExpr() || value.isNullLiteralExpr() || value.isMethodReferenceExpr()) {
            return Optional.of(new ReadValue("=" + value, ""));
        }
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            Node binding = LocalTypes.findDeclaration(value).orElse(null);
            if (binding instanceof Parameter parameter && summary != null) {
                for (int index = 0; index < summary.getParameters().size(); index++) {
                    if (summary.getParameter(index) == parameter && !ConstantValues.isReassigned(parameter)) {
                        return Optional.of(new ReadValue("#" + index, ""));
                    }
                }
                return Optional.empty();
            }
            if (binding instanceof VariableDeclarator variable) {
                FieldDeclaration field = variable.getParentNode().orElse(null) instanceof FieldDeclaration owner ? owner : null;
                boolean stable = field != null ? field.isFinal() : !ConstantValues.isReassigned(variable);
                Expression initial = variable.getInitializer().map(Nodes::unwrap).orElse(null);
                if (stable && initial != null && (initial.isNameExpr() || initial.isFieldAccessExpr()
                        && initial.asFieldAccessExpr().getScope().isThisExpr())) {
                    Node original = LocalTypes.findDeclaration(initial).orElse(null);
                    if (original != null && stableBinding(original)) {
                        return resolve(initial, summary, depth + 1);
                    }
                }
                if (stable && initial != null && !initial.isObjectCreationExpr() && !initial.isMethodCallExpr()) {
                    Optional<Object> literal = ConstantValues.evaluate(value);
                    if (literal.isPresent()) {
                        return Optional.of(constant(literal.get()));
                    }
                }
                if (field != null) {
                    return Optional.of(new ReadValue("@" + owner(variable) + ":" + variable.getNameAsString(), ""));
                }
            }
            String name = value.isNameExpr() ? value.asNameExpr().getNameAsString()
                    : value.asFieldAccessExpr().getNameAsString();
            if (binding == null) {
                return Optional.of(new ReadValue("@" + owner(value) + ":" + name, ""));
            }
            if (summary != null) {
                return Optional.empty();
            }
            return Optional.of(local(name, binding));
        }
        return ConstantValues.evaluate(value).map(ReadValue::constant);
    }

    public static ReadValue local(String name, Node binding) {
        return new ReadValue(name + "@" + binding.getBegin().map(Object::toString).orElse(""), "");
    }

    public static boolean stableBinding(Node node) {
        if (node instanceof VariableDeclarator variable && variable.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            return field.isFinal() || variable.getInitializer().isEmpty();
        }
        return !ConstantValues.isReassigned(node);
    }

    public static boolean isAccessor(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (name.startsWith("getAnd") || name.endsWith("AndGet") || name.startsWith("getNext")) {
            return false;
        }
        if (GETTER.matcher(name).matches()) {
            return true;
        }
        return call.getScope().flatMap(Types::projectType).filter(TypeDeclaration::isRecordDeclaration)
                .map(type -> type.asRecordDeclaration().getParameters().stream()
                        .anyMatch(component -> component.getNameAsString().equals(name))).orElse(false);
    }

    public static ReadValue constant(Object value) {
        return new ReadValue("=" + value.getClass().getName() + ":" + value, "");
    }

    public static String owner(Node node) {
        return node.findAncestor(TypeDeclaration.class)
                .map(type -> ((TypeDeclaration<?>) type).getFullyQualifiedName().orElse(type.getNameAsString())).orElse("");
    }

    public ReadValue member(String suffix) {
        return suffix.isEmpty() ? this : new ReadValue(root, path + suffix);
    }

    public Optional<ReadValue> bind(MethodCallExpr site, MethodDeclaration summary) {
        if (root.startsWith("#")) {
            int index = Integer.parseInt(root.substring(1));
            return index < site.getArguments().size() ? ReadSnapshot.capture(Nodes.unwrap(site.getArgument(index)), summary)
                    .map(argument -> argument.member(path)) : Optional.empty();
        }
        return Optional.of(this);
    }

    public Optional<String> label() {
        int position = root.indexOf('@');
        if (root.startsWith("=") || position <= 0) {
            return Optional.empty();
        }
        return Optional.of(root.substring(0, position) + path);
    }
}
