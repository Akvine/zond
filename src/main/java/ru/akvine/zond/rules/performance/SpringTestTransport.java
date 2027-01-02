package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.TypeImports;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** У Spring test client обмен с обработчиком внутри процесса и запрос к запущенному серверу имеют один API. */
public enum SpringTestTransport {
    IN_PROCESS, SERVER, PREPARATION, UNKNOWN;

    private static final String WEB = "org.springframework.test.web.reactive.server.WebTestClient";
    private static final String REST = "org.springframework.test.web.servlet.client.RestTestClient";
    private static final String CONTEXT = "org.springframework.test.web.reactive.server.ApplicationContextSpec";
    private static final Set<String> PREPARE = Set.of("get", "post", "put", "head", "patch", "delete", "options",
            "method", "mutate", "mutateWith", "uri", "header", "headers", "body", "bodyValue", "accept", "contentType");
    private static final Set<String> HANDLERS = Set.of("bindToController", "bindToApplicationContext",
            "bindToRouterFunction", "bindToWebHandler", "bindTo");
    private static final int MAX_STEPS = 24;

    public static SpringTestTransport of(MethodCallExpr call) {
        boolean exchange = call.getNameAsString().equals("exchange") && call.getArguments().isEmpty();
        if (!exchange && (!PREPARE.contains(call.getNameAsString())
                || call.getNameAsString().equals("get") && !call.getArguments().isEmpty())) {
            return UNKNOWN;
        }
        Expression client = call.getScope().map(Nodes::unwrap).orElse(null);
        for (int step = 0; step < MAX_STEPS && client instanceof MethodCallExpr request
                && PREPARE.contains(request.getNameAsString()); step++) {
            client = request.getScope().map(Nodes::unwrap).orElse(null);
        }
        if (client == null) {
            return UNKNOWN;
        }
        ClassOrInterfaceType type = LibraryTypes.declared(client).flatMap(value -> value.toClassOrInterfaceType())
                .orElse(null);
        if (type != null && isTestClient(type)) {
            return exchange ? binding(initial(client)) : PREPARATION;
        }
        if (client instanceof MethodCallExpr factory && factory.getNameAsString().equals("build")) {
            SpringTestTransport binding = binding(client);
            if (binding != UNKNOWN) {
                return exchange ? binding : PREPARATION;
            }
        }
        return UNKNOWN;
    }

    public static boolean isTestClient(ClassOrInterfaceType type) {
        return switch (type.getNameAsString()) {
            case "WebTestClient" -> matches(type, WEB);
            case "RestTestClient" -> matches(type, REST);
            default -> false;
        };
    }

    public static boolean matches(ClassOrInterfaceType type, String expected) {
        String actual = LibraryTypes.qualifiedName(type);
        if (actual.contains(".")) {
            return actual.equals(expected);
        }
        return type.findCompilationUnit().map(TypeImports::of).filter(imports -> {
            String namespace = expected.substring(0, expected.lastIndexOf('.'));
            return (imports.packageName().equals(namespace) || imports.wildcards().contains(namespace))
                    && expected.equals(namespace + "." + actual);
        }).isPresent();
    }

    public static Expression initial(Expression client) {
        Node root = LocalTypes.aliasRoot(client).orElse(null);
        if (root instanceof VariableDeclarator variable && root.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            if (!field.isFinal() || !(field.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
                return null;
            }
            if (variable.getInitializer().isPresent()) {
                return variable.getInitializer().get();
            }
            List<AssignExpr> assignments = owner.findAll(AssignExpr.class, write ->
                    LocalTypes.findDeclaration(write.getTarget()).orElse(null) == variable);
            return assignments.size() == 1 ? assignments.getFirst().getValue() : null;
        }
        return new LocalDefinitions(client).source(client);
    }

    public static SpringTestTransport binding(Expression client) {
        if (client == null || !(Nodes.unwrap(client) instanceof MethodCallExpr build)
                || !build.getNameAsString().equals("build") || build.getScope().isEmpty()) {
            return UNKNOWN;
        }
        Expression current = build.getScope().get();
        for (int step = 0; step < MAX_STEPS; step++) {
            current = LocalTypes.initialExpression(current);
            if (current instanceof ObjectCreationExpr spec) {
                return matches(spec.getType(), CONTEXT) ? IN_PROCESS : UNKNOWN;
            }
            if (!(current instanceof MethodCallExpr call)) {
                return UNKNOWN;
            }
            String name = call.getNameAsString();
            if (name.equals("bindToServer") || HANDLERS.contains(name)) {
                if (!LibrarySymbols.contract(call, WEB) && !LibrarySymbols.contract(call, REST)
                        && !samePackage(call)) {
                    return UNKNOWN;
                }
                return name.equals("bindToServer") ? SERVER : IN_PROCESS;
            }
            if (call.getScope().isEmpty() || Evidence.named(call, "clientConnector", "requestFactory", "exchangeFunction")) {
                return UNKNOWN;
            }
            current = call.getScope().get();
        }
        return UNKNOWN;
    }

    public static boolean samePackage(MethodCallExpr call) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null || !scope.isNameExpr() || LocalTypes.findDeclaration(scope).isPresent()) {
            return false;
        }
        String owner = call.findCompilationUnit().map(TypeImports::of).map(TypeImports::packageName).orElse("")
                + "." + scope.asNameExpr().getNameAsString();
        return owner.equals(WEB) || owner.equals(REST);
    }
}
