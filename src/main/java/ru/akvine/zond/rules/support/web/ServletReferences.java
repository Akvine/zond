package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.web.ServletCalls.Event;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/** Выбирает объект на текущем пути. Открытый поток сохраняет владельца даже после замены объекта в обёртке. */
public final class ServletReferences {
    public record Target(Node node, boolean request) {
    }

    private static final Set<String> REQUEST = Set.of("ServletRequest", "HttpServletRequest",
            "ServletRequestWrapper", "HttpServletRequestWrapper");
    private static final Set<String> RESPONSE = Set.of("ServletResponse", "HttpServletResponse",
            "ServletResponseWrapper", "HttpServletResponseWrapper");
    private final Map<Node, Target> streams = new IdentityHashMap<>();
    private final Map<Node, Expression> reassigned = new IdentityHashMap<>();
    private final ResponsePath path;

    public ServletReferences(ResponsePath path) {
        this.path = path;
    }

    public static boolean requestType(String name) {
        return REQUEST.contains(name);
    }

    public static boolean knownType(String name) {
        return requestType(name) || RESPONSE.contains(name);
    }

    public static boolean servletType(Expression scope, String name) {
        String suffix = ".servlet." + (name.startsWith("Http") ? "http." : "") + name;
        return LibraryTypes.compatible(scope, name, "jakarta" + suffix)
                || LibraryTypes.compatible(scope, name, "javax" + suffix);
    }

    public Target resolve(Event event) {
        MethodCallExpr call = event.call();
        if (event.operation().equals("setRequest") || event.operation().equals("setResponse")) {
            Expression wrapper = path.initial(event.receiver());
            if (wrapper instanceof ObjectCreationExpr creation && standardWrapper(creation)
                    && call.getArguments().size() == 1) {
                reassigned.put(wrapper, path.initial(call.getArgument(0)));
            }
            return null;
        }
        Target target = base(event.receiver());
        if (event.operation().equals("getWriter") || event.operation().equals("getOutputStream")) {
            streams.put(call, target);
        }
        return target;
    }

    private Target base(Expression original) {
        Expression reference = original;
        for (int step = 0; step < 12; step++) {
            Expression current = path.initial(reference);
            if (current instanceof MethodCallExpr call) {
                if (streams.containsKey(call)) {
                    return streams.get(call);
                }
                if ((call.getNameAsString().equals("getRequest") || call.getNameAsString().equals("getResponse"))
                        && call.getScope().isPresent() && call.getArguments().isEmpty()
                        && path.initial(call.getScope().get()) instanceof ObjectCreationExpr wrapper
                        && standardWrapper(wrapper)) {
                    reference = wrapper;
                    continue;
                }
                return null;
            }
            if (current.isCastExpr()) {
                reference = current.asCastExpr().getExpression();
                continue;
            }
            if (current instanceof ObjectCreationExpr wrapper && standardWrapper(wrapper)) {
                reference = reassigned.getOrDefault(wrapper, wrapper.getArgument(0));
                continue;
            }
            String type = LibraryTypes.declared(current).filter(item -> item.isClassOrInterfaceType())
                    .map(item -> item.asClassOrInterfaceType().getNameAsString()).orElse("");
            if (!knownType(type) || !servletType(current, type)) {
                return null;
            }
            Node declared = LocalTypes.aliasRoot(current).orElse(null);
            if (declared == null || ConstantValues.isReassigned(declared)) {
                return null;
            }
            return new Target(declared, requestType(type));
        }
        return null;
    }

    private static boolean standardWrapper(ObjectCreationExpr creation) {
        String type = creation.getType().getNameAsString();
        return creation.getArguments().size() == 1 && creation.getAnonymousClassBody().isEmpty()
                && type.endsWith("Wrapper") && knownType(type) && servletType(creation, type);
    }
}
