package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamChains;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Для PageRequest смещение задаётся номером страницы, для JPA и SQL — числом пропускаемых строк. */
public record PageOffset(Expression site, Expression value, String label, boolean next, Expression execution) {
    public PageOffset(Expression site, Expression value, String label, boolean next) {
        this(site, value, label, next, site);
    }

    private static final String REQUEST = "org.springframework.data.domain.PageRequest";
    private static final Set<String> LIMITS = Set.of("limit", "fetchFirst", "maxResults");
    private static final Set<String> PAGES = Set.of("Pageable", "PageRequest", "Page", "Slice", "PageImpl", "SliceImpl");
    private static final Set<String> CONTROLLERS = Set.of("RestController", "Controller");
    private static final Set<String> MAPPINGS = Set.of(
            "RequestMapping", "GetMapping", "PostMapping", "PutMapping", "PatchMapping", "DeleteMapping");

    public static boolean handler(Parameter parameter) {
        if (!parameter.getType().isClassOrInterfaceType()) {
            return false;
        }
        String type = LocalTypes.typeName(parameter.getType());
        return (type.equals("Pageable") || type.equals("PageRequest"))
                && LibraryTypes.compatible(parameter.getType(), "org.springframework.data.domain." + type)
                && parameter.getParentNode().orElse(null) instanceof MethodDeclaration method
                && Annotations.hasAny(method, MAPPINGS)
                && method.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(owner -> Annotations.hasAny(owner, CONTROLLERS)).isPresent();
    }

    public static PageOffset of(ObjectCreationExpr creation) {
        if (creation.getArguments().size() < 2 || !creation.getType().getNameAsString().equals("PageRequest")
                || !LibraryTypes.compatible(creation.getType(), REQUEST)) {
            return null;
        }
        return new PageOffset(creation, creation.getArgument(0), "new PageRequest(...)", false);
    }

    public static PageOffset of(MethodCallExpr call) {
        String name = call.getNameAsString();
        int count = call.getArguments().size();
        if (count >= 2 && name.equals("of") && request(call)) {
            String args = call.getArguments().stream().map(Nodes::receiverLabel).collect(Collectors.joining(", "));
            return new PageOffset(call, call.getArgument(0), "PageRequest.of(" + args + ")", false);
        }
        if (count == 1 && call.getScope().isPresent()) {
            boolean paging = switch (name) {
                case "withPage" -> pageReceiver(call);
                case "offset" -> limited(call);
                default -> false;
            };
            if (paging) {
                return new PageOffset(call, call.getArgument(0), name + "(...)", false);
            }
        }
        if (count == 0 && (name.equals("nextPageable") || name.equals("nextOrLastPageable") || name.equals("next"))
                && call.getScope().isPresent() && !(call.getParentNode().orElse(null) instanceof ExpressionStmt)
                && pageReceiver(call)) {
            return new PageOffset(call, call.getScope().get(), name + "()", true);
        }
        return null;
    }

    public static boolean request(MethodCallExpr call) {
        return call.getScope().isEmpty() ? JavaApiTypes.staticOwner(call, REQUEST) : MethodCalls.isStaticCallOn(call, REQUEST);
    }

    public static boolean pageReceiver(MethodCallExpr call) {
        Expression receiver = call.getScope().orElseThrow();
        String type = LocalTypes.typeOf(receiver).orElse("");
        if (PAGES.contains(type)) {
            return LibraryTypes.compatible(receiver, type, "org.springframework.data.domain." + type);
        }
        if (!type.isEmpty()) {
            return false;
        }
        return receiver instanceof MethodCallExpr parent && (request(parent)
                || MethodCalls.isStaticCallOn(parent, "org.springframework.data.domain.Pageable"))
                || receiver.isNameExpr() && Set.of("page", "pageable", "pageRequest", "slice")
                .contains(receiver.asNameExpr().getNameAsString());
    }

    public static boolean jpa(MethodCallExpr call) {
        Expression receiver = call.getScope().orElseThrow();
        String type = LocalTypes.typeOf(receiver).orElse("");
        return type.isEmpty() || type.endsWith("Query") || type.endsWith("Criteria") || type.endsWith("Loader");
    }

    public static boolean limited(MethodCallExpr call) {
        List<MethodCallExpr> before = StreamChains.callsBefore(call);
        return before.stream().anyMatch(step -> LIMITS.contains(step.getNameAsString()))
                || StreamChains.callsAfter(call).stream().anyMatch(step -> LIMITS.contains(step.getNameAsString()));
    }
}
