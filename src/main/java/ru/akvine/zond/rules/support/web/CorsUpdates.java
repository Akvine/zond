package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Объединяет цепочки и отдельные вызовы по конкретному объекту регистрации, а не по тексту файла. */
public final class CorsUpdates {
    private static final String MVC = "org.springframework.web.servlet.config.annotation.";
    private static final String REACTIVE = "org.springframework.web.reactive.config.";
    private static final String CONFIG = "org.springframework.web.cors.CorsConfiguration";
    private static final Set<String> UPDATES = Set.of("addMapping", "allowedOrigins", "allowedOriginPatterns",
            "setAllowedOrigins", "setAllowedOriginPatterns", "addAllowedOrigin", "addAllowedOriginPattern",
            "allowCredentials", "setAllowCredentials", "allowPrivateNetwork", "setAllowPrivateNetwork",
            "applyPermitDefaultValues", "combine");
    private static final Set<String> CHAIN = Set.of("allowedMethods", "allowedHeaders", "exposedHeaders",
            "maxAge", "allowCredentials", "allowPrivateNetwork", "allowedOrigins", "allowedOriginPatterns",
            "applyPermitDefaultValues", "combine");

    private final Node owner;
    private final Node receiver;
    private final List<MethodCallExpr> changes = new ArrayList<>();

    private CorsUpdates(Node owner, Node receiver) {
        this.owner = owner;
        this.receiver = receiver;
    }

    public static void collect(SourceFile file, Consumer<CorsPolicies.Finding> output) {
        Map<Node, Map<Node, CorsUpdates>> registrations = new IdentityHashMap<>();
        for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
            if (!UPDATES.contains(call.getNameAsString()) || call.getScope().isEmpty()) {
                continue;
            }
            Node receiver = receiver(call);
            if (receiver == null || ConstantValues.isUnreachable(call, file.unit())) {
                continue;
            }
            Node owner = Nodes.localBindingScope(call).orElse(file.unit());
            registrations.computeIfAbsent(owner, ignored -> new IdentityHashMap<>())
                    .computeIfAbsent(receiver, ignored -> new CorsUpdates(owner, receiver)).changes.add(call);
        }
        registrations.values().forEach(group -> group.values().forEach(sequence -> sequence.check(output)));
    }

    private void check(Consumer<CorsPolicies.Finding> output) {
        SpringConditions conditions = SpringConditions.forNode(owner);
        TypeDeclaration<?> type = owner.findAncestor(TypeDeclaration.class).orElse(null);
        if (type != null && conditions.match(type) == SpringConditions.Match.NO
                || owner instanceof MethodDeclaration method && conditions.match(method) == SpringConditions.Match.NO) {
            return;
        }
        changes.sort(Comparator.comparing(call -> call.getEnd().orElseThrow()));
        ResponsePath.explore(owner, owner, path -> {
            boolean fresh = receiver instanceof MethodCallExpr || receiver instanceof ObjectCreationExpr created
                    && created.getArguments().isEmpty();
            CorsPolicy state = new CorsPolicy(fresh);
            for (MethodCallExpr change : changes) {
                if (path.reachable(change, owner)) {
                    state.apply(change, path);
                }
            }
            CorsPolicies.Finding finding = state.finding();
            if (finding != null) {
                output.accept(finding);
            }
        });
    }

    private static Node receiver(MethodCallExpr call) {
        if (call.getNameAsString().equals("addMapping")) {
            return registration(call);
        }
        Expression current = call.getScope().orElseThrow();
        for (int step = 0; step < 32; step++) {
            current = LocalTypes.initialExpression(current);
            if (current instanceof MethodCallExpr previous) {
                if (previous.getNameAsString().equals("addMapping")) {
                    return registration(previous);
                }
                if (!CHAIN.contains(previous.getNameAsString()) || previous.getScope().isEmpty()) {
                    return null;
                }
                current = previous.getScope().get();
                continue;
            }
            if (current instanceof ObjectCreationExpr creation) {
                if (creation.getType().getNameAsString().equals("CorsRegistration")
                        && springType(creation, "CorsRegistration")) {
                    return creation;
                }
                return creation.getType().getNameAsString().equals("CorsConfiguration")
                        && LibraryTypes.compatible(creation, "CorsConfiguration", CONFIG) ? creation : null;
            }
            String name = LocalTypes.typeOf(current).orElse("");
            if (name.equals("CorsConfiguration") && LibraryTypes.compatible(current, name, CONFIG)
                    || name.equals("CorsRegistration") && springType(current, name)) {
                return LocalTypes.aliasRoot(current).filter(node -> !ConstantValues.isReassigned(node)).orElse(null);
            }
            return null;
        }
        return null;
    }

    private static Node registration(MethodCallExpr call) {
        Expression registry = call.getScope().orElse(null);
        return registry != null && LocalTypes.typeOf(registry).filter("CorsRegistry"::equals).isPresent()
                && springType(registry, "CorsRegistry") ? call : null;
    }

    private static boolean springType(Expression scope, String name) {
        return LibraryTypes.compatible(scope, name, MVC + name) || LibraryTypes.compatible(scope, name, REACTIVE + name);
    }
}
