package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.Position;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringConditions;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Значения стратегии API одного приложения. Неизвестная настройка не считается отсутствующей. */
public final class VersionSettings {
    private static final Set<String> CONFIGURERS = Set.of("ApiVersionConfigurer", "WebMvcConfigurer", "WebFluxConfigurer");
    private static final Set<String> APPLICATION = Set.of("SpringBootApplication", "EnableWebMvc", "EnableWebFlux");
    private static final Set<String> RESOLVERS = Set.of("useRequestHeader", "useQueryParam",
            "useMediaTypeParameter", "useVersionResolver", "usePathSegment");
    private static final String MVC = "spring.mvc.apiversion.";
    private static final String FLUX = "spring.webflux.apiversion.";

    public record Value(String text, Node node, Path file, int line) {
        public static Value source(String value, Node location) {
            return new Value(value, location, null, 0);
        }

        public boolean known() {
            return text != null && !Mappings.dynamic(text);
        }

        public void report(Review scan, String detail) {
            if (node != null) {
                scan.report(node, detail);
            } else {
                scan.report(file, line, detail);
            }
        }
    }

    private boolean application;
    private boolean customParser;
    private boolean customPolicy;
    private boolean external;
    private boolean uncertain;
    private int resolvers;
    private int configurers;
    private Value required;
    private Value fallback;
    private Value automatic;
    private Value selector;
    private Value configured;
    private final List<Value> segments = new ArrayList<>();
    private final List<Value> supported = new ArrayList<>();

    private VersionSettings() {
    }

    public static VersionSettings read(Review scan) {
        VersionSettings result = new VersionSettings();
        SpringConditions conditions = SpringConditions.of(scan.context());
        result.properties(scan.context(), conditions);
        for (SourceFile file : scan.context().sources()) {
            if (ExecutionSources.test(file)) {
                continue;
            }
            for (ClassOrInterfaceDeclaration type : file.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (Annotations.hasAny(type, APPLICATION)) {
                    result.application = true;
                }
                for (MethodDeclaration method : type.getMethods()) {
                    if (method.getNameAsString().equals("configureApiVersioning") && configures(method)) {
                        result.program(scan, method, type, conditions);
                    } else if (Annotations.has(method, "Bean")) {
                        result.bean(LocalTypes.typeName(method.getType()));
                    }
                }
            }
        }
        return result;
    }

    private void bean(String type) {
        if (type.equals("ApiVersionParser") || type.equals("ApiVersionStrategy")) {
            customParser = true;
        }
        if (Set.of("ApiVersionStrategy", "ApiVersionResolver", "WebMvcRegistrations", "WebFluxRegistrations",
                "WebMvcConfigurer", "WebFluxConfigurer").contains(type)) {
            external = true;
        }
    }

    private static boolean configures(MethodDeclaration method) {
        if (method.getParameters().size() != 1
                || !LocalTypes.typeName(method.getParameter(0).getType()).equals("ApiVersionConfigurer")) {
            return false;
        }
        return method.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .noneMatch(item -> CONFIGURERS.contains(item.getName().getIdentifier())
                        && !item.getNameAsString().startsWith("org.springframework.web."));
    }

    private void program(Review scan, MethodDeclaration method, ClassOrInterfaceDeclaration owner,
                         SpringConditions conditions) {
        SpringConditions.Match active = conditions.match(owner);
        if (active == SpringConditions.Match.NO) {
            return;
        }
        if (active == SpringConditions.Match.UNKNOWN || ++configurers > 1) {
            uncertain = true;
        }
        application |= Annotations.has(owner, "Configuration");
        Set<String> variables = new HashSet<>();
        variables.add(method.getParameter(0).getNameAsString());
        for (VariableDeclarator local : method.findAll(VariableDeclarator.class)) {
            if (local.getInitializer().map(value -> onConfig(value, variables)).orElse(false)
                    && !ConstantValues.isReassigned(local)) {
                variables.add(local.getNameAsString());
            }
        }
        List<MethodCallExpr> calls = new ArrayList<>(method.findAll(MethodCallExpr.class));
        calls.sort(Comparator.comparing(call -> call.getEnd().orElse(Position.HOME)));
        for (MethodCallExpr call : calls) {
            if (call.getScope().filter(scope -> onConfig(scope, variables)).isEmpty()) {
                if (call.getArguments().stream().anyMatch(arg -> onConfig(arg, variables))) {
                    external = true;
                    customParser = true;
                }
                continue;
            }
            if (inBranch(call, method)) {
                uncertain = true;
            }
            apply(call, scan.classes());
        }
    }

    private static boolean inBranch(Node node, MethodDeclaration method) {
        for (Node owner = node.getParentNode().orElse(null); owner != null && owner != method;
             owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof IfStmt || owner instanceof SwitchEntry || owner instanceof ConditionalExpr
                    || owner instanceof LambdaExpr || owner instanceof ForEachStmt || owner instanceof TryStmt) {
                return true;
            }
        }
        return false;
    }

    private static boolean onConfig(Expression source, Set<String> variables) {
        Expression receiver = Nodes.unwrap(source);
        while (receiver.isMethodCallExpr() && receiver.asMethodCallExpr().getScope().isPresent()) {
            receiver = Nodes.unwrap(receiver.asMethodCallExpr().getScope().get());
        }
        return receiver.isNameExpr() && variables.contains(receiver.asNameExpr().getNameAsString());
    }

    private void apply(MethodCallExpr call, ProjectClasses classes) {
        String name = call.getNameAsString();
        if (RESOLVERS.contains(name)) {
            resolvers++;
        }
        if (call.getArguments().isEmpty()) {
            return;
        }
        Value selected = source(call.getArgument(0), classes);
        switch (name) {
            case "usePathSegment" -> {
                segments.add(selected);
                if (call.getArguments().size() == 1) {
                    selector = selected;
                }
            }
            case "setVersionParser" -> customParser = true;
            case "setSupportedVersionPredicate" -> customPolicy = true;
            case "setVersionRequired" -> required = selected;
            case "setDefaultVersion" -> fallback = selected;
            case "detectSupportedVersions" -> automatic = selected;
            case "addSupportedVersions" -> call.getArguments().forEach(arg -> supported.add(source(arg, classes)));
            default -> {
                return;
            }
        }
        configured = selected;
    }

    private static Value source(Expression expression, ProjectClasses classes) {
        String value = Mappings.literal(expression, classes)
                .or(() -> ConstantValues.evaluate(expression).map(Object::toString)).orElse(null);
        return Value.source(value, expression);
    }

    private void properties(ScanContext context, SpringConditions conditions) {
        Set<String> seen = new HashSet<>();
        Set<String> families = new HashSet<>();
        for (ConfigFile file : context.configFiles()) {
            for (ConfigProperty property : file.productionProperties()) {
                String key = ConfigKeys.normalize(property.key());
                if (key.equals("spring.config.import") || key.startsWith("spring.cloud.config.")) {
                    external = true;
                }
                String prefix = key.startsWith(MVC) ? MVC : key.startsWith(FLUX) ? FLUX : null;
                if (prefix == null) {
                    continue;
                }
                String member = key.substring(prefix.length());
                String text = conditions.setting(property.key()).orElse(null);
                if (text == null) {
                    if (member.startsWith("use.")) {
                        external = true;
                    }
                    if (member.startsWith("supported")) {
                        customPolicy = true;
                    }
                    continue;
                }
                if (!text.equals(property.value()) && !String.valueOf(property.value()).contains("$") || !seen.add(key)) {
                    continue;
                }
                families.add(prefix);
                property(member, new Value(text, null, file.path(), property.line()));
            }
        }
        uncertain = families.size() > 1;
    }

    private void property(String member, Value value) {
        if (member.startsWith("use.")) {
            resolvers++;
            if (member.equals("use.pathsegment")) {
                selector = value;
                segments.add(value);
            }
        } else if (member.equals("required")) {
            required = value;
        } else if (member.equals("default")) {
            fallback = value;
        } else if (member.equals("detectsupported")) {
            automatic = value;
        } else if (member.equals("supported") || member.startsWith("supported[")) {
            for (String item : value.text().split(",")) {
                supported.add(new Value(item.trim(), null, value.file(), value.line()));
            }
        } else {
            return;
        }
        configured = value;
    }

    public boolean missingResolver() {
        return !external && !uncertain && resolvers == 0 && (application || configured != null);
    }

    public boolean standardParser() {
        return !uncertain && !customParser;
    }

    public boolean declaringDefaultAndRequired() {
        return !uncertain && fallback != null && fallback.known() && !fallback.text().isBlank()
                && required != null && "true".equalsIgnoreCase(required.text());
    }

    public boolean restricted() {
        return standardParser() && resolvers > 0 && !external && !customPolicy
                && automatic != null && "false".equalsIgnoreCase(automatic.text())
                && supported.stream().allMatch(item -> item.known()
                && ApiVersions.semantic(item.text(), false).isPresent());
    }

    public boolean hasResolver() {
        return resolvers > 0;
    }

    public Value required() {
        return required;
    }

    public Value fallback() {
        return fallback;
    }

    public Value configured() {
        return configured;
    }

    public Value pathSegment() {
        return !uncertain && !external && resolvers == 1 ? selector : null;
    }

    public List<Value> segments() {
        return List.copyOf(segments);
    }

    public List<Value> supported() {
        return List.copyOf(supported);
    }
}
