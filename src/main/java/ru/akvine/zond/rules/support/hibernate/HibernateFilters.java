package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

/** Сопоставляет фильтры, параметры и чтения на конкретном экземпляре Session. */
public final class HibernateFilters {
    private static final Set<String> CONFIGURATION = Set.of("enableFilter", "disableFilter");
    private static final Set<String> BINDING = Set.of("setParameter", "setParameterList");
    private static final Set<String> TERMINALS = Set.of("list", "getResultList", "getResultStream", "stream",
            "uniqueResult", "uniqueResultOptional", "getSingleResult", "getSingleResultOrNull", "executeUpdate");

    private final Review scan;
    private final HibernateMappings mappings;
    private final FilterCatalog filters;

    private HibernateFilters(Review scan) {
        this.scan = scan;
        this.mappings = HibernateMappings.of(scan);
        this.filters = FilterCatalog.of(scan);
    }

    public static void inspect(Review scan, boolean key) {
        HibernateFilters analysis = new HibernateFilters(scan);
        if (analysis.filters.isEmpty()) {
            return;
        }
        if (key) {
            scan.calls("find", "get", "getReference", "load").filter(OrmCalls::readsKey)
                    .forEach(call -> analysis.inspectRead(call, true));
        } else {
            for (ClassOrInterfaceDeclaration type : analysis.mappings.entities()) {
                analysis.filters.each(type, analysis::checkCondition);
            }
            scan.calls("enableFilter", "getEnabledFilter").forEach(analysis::checkBindings);
            scan.calls("createSelectionQuery", "createQuery", "find", "get")
                    .filter(call -> OrmCalls.readsKey(call) || executes(call))
                    .forEach(call -> analysis.inspectRead(call, false));
        }
    }

    private void checkCondition(FilterCatalog.Use use) {
        Set<String> missing = new LinkedHashSet<>(use.usedParameters());
        missing.removeAll(use.definition().parameters().keySet());
        if (!missing.isEmpty()) {
            scan.report(use.node(), "В условии фильтра " + use.definition().name() + " есть параметры "
                    + missing + ", отсутствующие в @FilterDef. Проверьте имена @ParamDef.");
        }
    }

    private void inspectRead(MethodCallExpr read, boolean checkKey) {
        Node session = OrmCalls.session(read);
        if (session == null) {
            return;
        }
        ClassOrInterfaceDeclaration entity = OrmCalls.target(read, mappings).orElse(null);
        MethodDeclaration owner = read.findAncestor(MethodDeclaration.class).orElse(null);
        if (entity == null || owner == null || Nodes.isInNestedScope(read, owner)) {
            return;
        }
        filters.each(entity, use -> {
            FilterCatalog.Definition definition = use.definition();
            if (checkKey && definition.byKey() || !checkKey && OrmCalls.readsKey(read) && !definition.byKey()) {
                return;
            }
            Activation active = activation(read, owner, session, definition);
            if (!active.enabled()) {
                return;
            }
            if (checkKey) {
                scan.report(read, "Чтение " + entity.getNameAsString() + " по ключу обходит фильтр "
                        + definition.name() + ". Для поддерживаемых версий Hibernate проверьте"
                        + " @FilterDef(applyToLoadByKey = true) или используйте запрос с явным условием.");
            } else if (active.enable() != null) {
                checkMissing(use, active.enable(), owner, read);
            }
        });
    }

    public record Activation(boolean enabled, MethodCallExpr enable) {
    }

    private Activation activation(MethodCallExpr read, MethodDeclaration method, Node session,
                                  FilterCatalog.Definition definition) {
        Activation state = new Activation(definition.auto(), null);
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (!CONFIGURATION.contains(call.getNameAsString()) || !Evidence.before(call, read)
                    || Branches.areExclusive(call, read) || Nodes.isInNestedScope(call, method)
                    || OrmCalls.session(call) != session || call.getArguments().size() != 1) {
                continue;
            }
            Optional<String> name = mappings.text(call.getArgument(0));
            if (name.isPresent() && !name.get().equals(definition.name())) {
                continue;
            }
            boolean enabled = name.isPresent() && call.getNameAsString().equals("enableFilter")
                    && !Branches.isConditionalBefore(call, read);
            state = new Activation(enabled, enabled ? call : null);
        }
        return state;
    }

    private void checkMissing(FilterCatalog.Use use, MethodCallExpr enable, MethodDeclaration method, MethodCallExpr read) {
        Set<String> needed = new LinkedHashSet<>(use.usedParameters());
        needed.removeAll(use.definition().resolved());
        if (needed.isEmpty() || !use.definition().parameters().keySet().containsAll(needed)) {
            return;
        }
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (!Evidence.before(call, read) || Branches.areExclusive(call, read) || Nodes.isInNestedScope(call, method)) {
                continue;
            }
            if (BINDING.contains(call.getNameAsString()) && bindingRoot(call) == enable) {
                if (call.getArguments().size() < 2) {
                    return;
                }
                String parameter = mappings.text(call.getArgument(0)).orElse("");
                if (!use.definition().parameters().containsKey(parameter)) {
                    return;
                }
                needed.remove(parameter);
            } else if (!Nodes.isInside(enable, call) && Evidence.before(enable, call)
                    && (call.getNameAsString().equals("getEnabledFilter")
                    || call.getArguments().stream().anyMatch(arg -> root(arg) == enable || passesSession(arg, enable)))) {
                return;
            }
        }
        if (!needed.isEmpty() && !escapes(enable)) {
            scan.report(read, "После enableFilter для " + use.definition().name()
                    + " не заданы значения " + needed + ". Задайте их до выполнения запроса.");
        }
    }

    private boolean passesSession(Expression argument, MethodCallExpr enable) {
        return LocalTypes.findDeclaration(argument).orElse(null) == OrmCalls.session(enable);
    }

    private static boolean escapes(MethodCallExpr enable) {
        Node top = enable;
        while (top.getParentNode().orElse(null) instanceof MethodCallExpr next) {
            if (next.getScope().orElse(null) != top || !BINDING.contains(next.getNameAsString())) {
                return true;
            }
            top = next;
        }
        return top.getParentNode().filter(parent -> parent instanceof VariableDeclarator
                || parent instanceof com.github.javaparser.ast.stmt.ExpressionStmt).isEmpty();
    }

    private void checkBindings(MethodCallExpr enable) {
        if (enable.getArguments().size() != 1 || OrmCalls.session(enable) == null) {
            return;
        }
        FilterCatalog.Definition definition = mappings.text(enable.getArgument(0)).map(name -> filters.named(name, enable)).orElse(null);
        MethodDeclaration owner = enable.findAncestor(MethodDeclaration.class).orElse(null);
        if (definition == null || owner == null) {
            return;
        }
        for (MethodCallExpr binding : owner.findAll(MethodCallExpr.class)) {
            if (!BINDING.contains(binding.getNameAsString()) || binding.getArguments().size() < 2
                    || bindingRoot(binding) != enable) {
                continue;
            }
            String name = mappings.text(binding.getArgument(0)).orElse(null);
            if (name == null) {
                continue;
            }
            String type = definition.parameters().get(name);
            if (type == null) {
                scan.report(binding, "У фильтра " + definition.name() + " нет параметра " + name
                        + ". Сверьте имя с @ParamDef.");
            } else if (binding.getNameAsString().equals("setParameter") && incompatible(type, binding.getArgument(1))) {
                scan.report(binding, "Параметр " + name + " фильтра " + definition.name()
                        + " объявлен как " + type + ". Значение имеет другой тип.");
            }
        }
    }

    private static boolean incompatible(String type, Expression value) {
        if (value.isStringLiteralExpr() || value.isTextBlockLiteralExpr()) {
            return Set.of("Boolean", "Integer", "Long", "Double", "Float", "UUID", "LocalDate", "Instant").contains(type);
        }
        if (value.isBooleanLiteralExpr()) {
            return Set.of("String", "Integer", "Long", "Double", "Float").contains(type);
        }
        return (value.isIntegerLiteralExpr() || value.isLongLiteralExpr() || value.isDoubleLiteralExpr())
                && (type.equals("Boolean") || type.equals("String"));
    }

    private static MethodCallExpr bindingRoot(MethodCallExpr call) {
        return call.getScope().map(HibernateFilters::root).orElse(null);
    }

    private static MethodCallExpr root(Expression receiver) {
        Expression current = receiver;
        for (int i = 0; i < 16; i++) {
            current = Nodes.unwrap(current);
            if (current instanceof MethodCallExpr call) {
                if (call.getNameAsString().equals("enableFilter") || call.getNameAsString().equals("getEnabledFilter")) {
                    return call;
                }
                if (!BINDING.contains(call.getNameAsString()) || call.getScope().isEmpty()) {
                    return null;
                }
                current = call.getScope().get();
            } else {
                current = LocalTypes.stableLocal(current).flatMap(VariableDeclarator::getInitializer).orElse(null);
                if (current == null) {
                    return null;
                }
            }
        }
        return null;
    }

    private static boolean executes(MethodCallExpr call) {
        if (!call.getNameAsString().equals("createSelectionQuery") && !call.getNameAsString().equals("createQuery")) {
            return false;
        }
        Node current = call;
        while (current.getParentNode().orElse(null) instanceof MethodCallExpr next && next.getScope().orElse(null) == current) {
            if (TERMINALS.contains(next.getNameAsString())) {
                return true;
            }
            current = next;
        }
        return false;
    }
}
