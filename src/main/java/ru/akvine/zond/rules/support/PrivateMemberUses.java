package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import ru.akvine.zond.models.SourceFile;

/** Локальный граф обращений. Приватный цикл без входящего пути не делает поля используемыми. */
public final class PrivateMemberUses {
    private static final Set<String> SERIALIZATION = Set.of(
            "readObject", "writeObject", "readResolve", "writeReplace", "readObjectNoData");
    private static final Set<String> CLASS_METHODS = Set.of("getDeclaredMethod", "getMethod");
    private static final Set<String> CLASS_FIELDS = Set.of("getDeclaredField", "getField");
    private static final Set<String> LOOKUP_METHODS = Set.of("findStatic", "findVirtual", "findSpecial", "findMethod",
            "invokeMethod");
    private static final Set<String> LOOKUP_FIELDS = Set.of("findGetter", "findSetter", "findStaticGetter",
            "findStaticSetter", "findVarHandle", "findStaticVarHandle", "findField", "setField", "getField");

    private final Map<String, List<MethodDeclaration>> methods = new HashMap<>();
    private final Map<String, List<VariableDeclarator>> fields = new HashMap<>();
    private final Set<String> trackedNames = new HashSet<>();
    private final Map<Node, Set<Node>> edges = new IdentityHashMap<>();
    private final Set<Node> live = identitySet();
    private final Set<Node> writtenFields = identitySet();
    private final Set<Node> hasCaller = identitySet();
    private final Set<Node> externalSignature = identitySet();
    private final Set<Node> callbacks = identitySet();
    private final Map<LambdaExpr, Boolean> dormant = new IdentityHashMap<>();

    public PrivateMemberUses(SourceFile file) {
        for (MethodDeclaration method : file.nodesOf(MethodDeclaration.class)) {
            if (candidate(method)) {
                methods.computeIfAbsent(method.getNameAsString(), ignored -> new ArrayList<>()).add(method);
                method.getParameters().forEach(parameter -> trackedNames.add(parameter.getNameAsString()));
            } else {
                live.add(method);
            }
        }
        for (FieldDeclaration field : file.nodesOf(FieldDeclaration.class)) {
            for (VariableDeclarator variable : field.getVariables()) {
                if (field.isPrivate()) {
                    fields.computeIfAbsent(variable.getNameAsString(), ignored -> new ArrayList<>()).add(variable);
                    trackedNames.add(variable.getNameAsString());
                }
                if (!field.isPrivate() || !field.getAnnotations().isEmpty()) {
                    live.add(variable);
                }
            }
        }
        if (fields.isEmpty() && methods.isEmpty()) {
            return;
        }
        // Публичная перегрузка может оказаться единственным точным совпадением.
        for (MethodDeclaration method : file.nodesOf(MethodDeclaration.class)) {
            List<MethodDeclaration> overloads = methods.get(method.getNameAsString());
            if (overloads != null && live.contains(method)) {
                overloads.add(method);
            }
        }
        for (VariableDeclarator variable : file.nodesOf(VariableDeclarator.class)) {
            Expression initial = variable.getInitializer().map(Nodes::unwrap).orElse(null);
            if (initial instanceof LambdaExpr || initial instanceof MethodReferenceExpr) {
                callbacks.add(variable);
                trackedNames.add(variable.getNameAsString());
            }
        }
        for (NameExpr name : file.nodesOf(NameExpr.class)) {
            if (trackedNames.contains(name.getNameAsString())) {
                LocalTypes.findDeclaration(name)
                        .filter(target -> !(target.getParentNode().orElse(null) instanceof FieldDeclaration)
                                || !shadowedByPattern(name))
                        .ifPresent(target -> link(name, target));
            }
        }
        for (FieldAccessExpr access : file.nodesOf(FieldAccessExpr.class)) {
            if (fields.containsKey(access.getNameAsString())) {
                if (access.getScope().isThisExpr()) {
                    Node target = LocalTypes.findDeclaration(access).orElse(null);
                    if (target != null) {
                        link(access, target);
                        continue;
                    }
                }
                field(access, access.getNameAsString(), receiver(access.getScope(), access));
            }
        }
        ReflectiveCalls lookups = ReflectiveCalls.of(file);
        for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
            if (methods.containsKey(call.getNameAsString())) {
                method(call, call.getNameAsString(), receiver(call.getScope().orElse(null), call), call.getArguments().size());
            }
            List<MethodDeclaration> targets = lookups.targets(call);
            if (targets.isEmpty()) {
                reflection(call);
            } else {
                for (MethodDeclaration target : targets) {
                    if (candidate(target) && target.findCompilationUnit().orElse(null) == file.unit()) {
                        externalSignature.add(target);
                        link(call, target);
                    }
                }
            }
        }
        for (MethodReferenceExpr reference : file.nodesOf(MethodReferenceExpr.class)) {
            Expression scope = reference.getScope();
            if (scope.isTypeExpr()) {
                String name = LocalTypes.typeName(scope.asTypeExpr().getType());
                if (trackedNames.contains(name)) {
                    LocalTypes.findDeclaration(reference, name).ifPresent(target -> link(reference, target));
                }
            }
            if (methods.containsKey(reference.getIdentifier())) {
                method(reference, reference.getIdentifier(), receiver(scope, reference), -1);
            }
        }
        for (AnnotationExpr annotation : file.nodesOf(AnnotationExpr.class)) {
            framework(annotation);
        }
        ArrayDeque<Node> pending = new ArrayDeque<>(live);
        while (!pending.isEmpty()) {
            for (Node target : edges.getOrDefault(pending.removeFirst(), Set.of())) {
                if (live.add(target)) {
                    pending.addLast(target);
                }
            }
        }
    }

    public static Set<Node> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    public static boolean candidate(MethodDeclaration method) {
        return method.isPrivate() && (method.getAnnotations().isEmpty() || MethodAdvice.onlyAdvice(method))
                && !SERIALIZATION.contains(method.getNameAsString())
                && !ApplicationEntrypoints.registered(method) && !ReflectiveCalls.external(method);
    }

    public static boolean shadowedByPattern(NameExpr use) {
        String name = use.getNameAsString();
        Node child = use;
        for (Node node = use.getParentNode().orElse(null); node != null && !(node instanceof TypeDeclaration<?>);
                node = node.getParentNode().orElse(null)) {
            if (node instanceof IfStmt branch && child == branch.getThenStmt() && defines(branch.getCondition(), name)) {
                return true;
            }
            if (node instanceof BinaryExpr and && and.getOperator() == BinaryExpr.Operator.AND
                    && child == and.getRight() && defines(and.getLeft(), name)) {
                return true;
            }
            if (node instanceof SwitchEntry entry && entry.getLabels().stream().anyMatch(label ->
                    label instanceof TypePatternExpr pattern && pattern.getNameAsString().equals(name))) {
                return true;
            }
            child = node;
        }
        return false;
    }

    public static boolean defines(Expression condition, String name) {
        Expression current = Nodes.unwrap(condition);
        if (current instanceof BinaryExpr and && and.getOperator() == BinaryExpr.Operator.AND) {
            return defines(and.getLeft(), name) || defines(and.getRight(), name);
        }
        return current instanceof InstanceOfExpr test && test.getPattern().orElse(null) instanceof TypePatternExpr pattern
                && pattern.getNameAsString().equals(name);
    }

    public boolean used(Node target) {
        return live.contains(target);
    }

    public boolean written(VariableDeclarator field) {
        return writtenFields.contains(field);
    }

    // В x = value прежнее значение x не читается. В x[i] = value, x.y = value и x += value оно нужно.
    public static boolean simpleStore(Node site) {
        Node target = site;
        while (target.getParentNode().orElse(null) instanceof EnclosedExpr parentheses) {
            target = parentheses;
        }
        return target.getParentNode().orElse(null) instanceof AssignExpr assignment
                && assignment.getTarget() == target && assignment.getOperator() == AssignExpr.Operator.ASSIGN;
    }

    /** Цепочки приватных методов с внешним вызывающим методом разбирает проектное правило jr:205. */
    public boolean uncalled(MethodDeclaration method) {
        return !live.contains(method) && !hasCaller.contains(method);
    }

    public boolean checkParameters(MethodDeclaration method) {
        return live.contains(method) && !externalSignature.contains(method);
    }

    public void link(Node site, Node target) {
        if (target instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration && simpleStore(site)) {
            writtenFields.add(variable);
            return;
        }
        Node enclosing = Nodes.enclosingCallable(site).orElse(null);
        if (ConstantValues.isUnreachable(site, enclosing)) {
            return;
        }
        Node from = enclosing instanceof MethodDeclaration ? enclosing : null;
        for (Node node = site; node != null && node != enclosing; node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr lambda && dormant.computeIfAbsent(lambda, LazyPipeline::insideDormantCallback)) {
                return;
            }
            if (callbacks.contains(node)) {
                from = node;
                break;
            }
        }
        if (target instanceof MethodDeclaration && from instanceof MethodDeclaration && from != target) {
            hasCaller.add(target);
        }
        if (from == null) {
            live.add(target);
        } else {
            edges.computeIfAbsent(from, ignored -> identitySet()).add(target);
        }
    }

    public static String owner(Node node) {
        return node.findAncestor(TypeDeclaration.class).map(type -> type.getNameAsString()).orElse("");
    }

    public String receiver(Expression scope, Node site) {
        if (scope == null) {
            return null;
        }
        Expression target = Nodes.unwrap(scope);
        if (target.isThisExpr()) {
            return target.asThisExpr().getTypeName().map(name -> name.getIdentifier()).orElseGet(() -> owner(site));
        }
        if (target.isClassExpr()) {
            return LocalTypes.typeName(target.asClassExpr().getType());
        }
        if (target.isTypeExpr()) {
            String name = LocalTypes.typeName(target.asTypeExpr().getType());
            return receiverType(site, name);
        }
        if (target.isNameExpr()) {
            return receiverType(site, target.asNameExpr().getNameAsString());
        }
        String type = LocalTypes.typeOf(target).orElse(null);
        if (type == null && target instanceof MethodCallExpr call) {
            return chainedReceiver(call);
        }
        return type;
    }

    // В value.touch().touch() тип результата первого вызова может быть известен из того же файла.
    // Идём от основания цепочки, останавливаясь на неоднозначной перегрузке.
    public String chainedReceiver(MethodCallExpr call) {
        ArrayDeque<MethodCallExpr> chain = new ArrayDeque<>();
        Expression base = call;
        while (base instanceof MethodCallExpr step) {
            if (!methods.containsKey(step.getNameAsString()) || step.getScope().isEmpty()) {
                return null;
            }
            chain.addFirst(step);
            base = Nodes.unwrap(step.getScope().get());
        }
        String current = receiver(base, call);
        for (MethodCallExpr step : chain) {
            if (current == null) {
                return null;
            }
            String expected = current;
            List<MethodDeclaration> overloads = methods.get(step.getNameAsString()).stream()
                    .filter(method -> expected.equals(owner(method)) && MethodCalls.matches(method, step))
                    .toList();
            MethodDeclaration declaration = MethodCalls.selectOverload(step, overloads).orElse(null);
            if (declaration == null || ElementTypes.isTypeVariable(declaration.getType())) {
                return null;
            }
            current = LocalTypes.typeName(declaration.getType());
        }
        return current;
    }

    public static String receiverType(Node site, String name) {
        Node declaration = LocalTypes.findDeclaration(site, name).orElse(null);
        // Если тип параметра лямбды неизвестен, имя параметра нельзя считать именем класса.
        return declaration == null ? name : LocalTypes.declaredType(declaration).orElse(null);
    }

    public void field(Node site, String name, String type) {
        for (VariableDeclarator field : fields.getOrDefault(name, List.of())) {
            if (type == null || type.equals(owner(field))) {
                link(site, field);
            }
        }
    }

    public void method(Node site, String name, String type, int arity) {
        List<MethodDeclaration> candidates = methods.getOrDefault(name, List.of()).stream()
                .filter(method -> MethodSignatures.acceptsArity(method, arity))
                .filter(method -> type == null || type.equals(owner(method))).toList();
        if (type == null && site instanceof MethodCallExpr call && call.getScope().isEmpty()
                && call.getNameAsString().equals(name)) {
            List<MethodDeclaration> lexical = List.of();
            for (Node parent = site; parent != null; parent = parent.getParentNode().orElse(null)) {
                if (parent instanceof TypeDeclaration<?> || parent instanceof ObjectCreationExpr) {
                    Node declaration = parent;
                    lexical = candidates.stream().filter(method -> method.getParentNode().orElse(null) == declaration).toList();
                    if (!lexical.isEmpty()) {
                        break;
                    }
                }
            }
            candidates = lexical;
        }
        if (candidates.size() > 1 && site instanceof MethodCallExpr call && call.getNameAsString().equals(name)) {
            List<MethodDeclaration> exact = candidates.stream().filter(method -> exactTypes(call, method)).toList();
            if (exact.size() == 1) {
                candidates = exact;
            }
        }
        if (site instanceof MethodReferenceExpr reference && type != null) {
            candidates = ReferenceOverloads.select(reference, candidates);
        }
        for (MethodDeclaration target : candidates) {
            if (!candidate(target)) {
                continue;
            }
            if (!(site instanceof MethodCallExpr call) || !call.getNameAsString().equals(name)) {
                externalSignature.add(target);
            }
            link(site, target);
        }
    }

    public static boolean exactTypes(MethodCallExpr call, MethodDeclaration method) {
        if (method.getParameters().size() != call.getArguments().size()) {
            return false;
        }
        for (int i = 0; i < method.getParameters().size(); i++) {
            String type = LocalTypes.typeName(method.getParameter(i).getType());
            if (LocalTypes.typeOf(call.getArgument(i)).filter(type::equals).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    public void reflection(MethodCallExpr call) {
        String operation = call.getNameAsString();
        boolean classMember = CLASS_METHODS.contains(operation) || CLASS_FIELDS.contains(operation)
                && call.getArguments().size() == 1;
        boolean method = CLASS_METHODS.contains(operation) || LOOKUP_METHODS.contains(operation);
        int index = classMember ? 0 : 1;
        if ((!method && !CLASS_FIELDS.contains(operation) && !LOOKUP_FIELDS.contains(operation))
                || call.getArguments().size() <= index) {
            return;
        }
        String name = ConstantValues.evaluate(call.getArgument(index)).filter(String.class::isInstance)
                .map(String.class::cast).orElse(null);
        if (name == null) {
            return;
        }
        Expression scope = classMember ? call.getScope().orElse(null) : call.getArgument(0);
        String type = receiver(scope, call);
        if (classMember && scope != null && !scope.isClassExpr()) {
            type = scope.isMethodCallExpr() && scope.asMethodCallExpr().getNameAsString().equals("getClass")
                    ? receiver(scope.asMethodCallExpr().getScope().orElse(null), call) : null;
        }
        if (method) {
            boolean knownCount = classMember && call.getArguments().stream().skip(1).allMatch(Expression::isClassExpr);
            method(call, name, type, knownCount ? call.getArguments().size() - 1 : -1);
        } else {
            field(call, name, type);
        }
    }

    public void framework(AnnotationExpr annotation) {
        String name = annotation.getName().getIdentifier();
        if (name.equals("MethodSource")) {
            for (StringLiteralExpr literal : annotation.findAll(StringLiteralExpr.class)) {
                String value = literal.asString();
                int separator = value.lastIndexOf('#');
                String type = separator < 0 ? owner(annotation) : value.substring(0, separator);
                method(annotation, value.substring(separator + 1), type.substring(type.lastIndexOf('.') + 1), -1);
            }
        }
        if (name.equals("Bean") && annotation.isNormalAnnotationExpr()
                && annotation.getParentNode().orElse(null) instanceof MethodDeclaration factory) {
            annotation.asNormalAnnotationExpr().getPairs().stream()
                    .filter(pair -> Set.of("initMethod", "destroyMethod").contains(pair.getNameAsString()))
                    .filter(pair -> pair.getValue().isStringLiteralExpr())
                    .forEach(pair -> method(annotation, pair.getValue().asStringLiteralExpr().asString(),
                            LocalTypes.typeName(factory.getType()), 0));
        }
    }
}
