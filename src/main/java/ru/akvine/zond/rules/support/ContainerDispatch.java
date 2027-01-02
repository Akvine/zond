package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CallChains.Step;

import java.util.Set;

/** Хук контейнера не означает, что при поиске любого бина создаются все реализации интерфейса. */
public final class ContainerDispatch {
    private static final Set<String> FACTORY_HOOKS = Set.of("getObject", "getObjectType", "isSingleton", "isPrototype");
    private static final Set<String> LOOKUPS = Set.of("getBean", "doGetBean", "getObjectFromFactoryBean",
            "doGetObjectFromFactoryBean", "getTypeForFactoryBean", "isSingleton", "isPrototype", "isTypeMatch");

    private ContainerDispatch() {
    }

    public static boolean permits(CallGraph graph, Node entry, Step previous, CallGraph.Call edge) {
        MethodCallExpr site = edge.site();
        String name = site.getNameAsString();
        boolean initialize = name.equals("afterPropertiesSet")
                && previous.method().getNameAsString().equals("invokeInitMethods");
        boolean destroy = name.equals("destroy") && previous.method().getNameAsString().equals("destroyBean");
        boolean factory = FACTORY_HOOKS.contains(name) && LOOKUPS.contains(previous.method().getNameAsString());
        if ((!initialize && !destroy && !factory) || graph.targetsOf(site).size() < 2) {
            return true;
        }
        MethodDeclaration declared = graph.declarationOf(site).orElse(null);
        String contract = declared != null && declared.getParentNode().orElse(null) instanceof TypeDeclaration<?> type
                ? type.getNameAsString() : "";
        boolean framework = previous.method().findCompilationUnit().flatMap(unit -> unit.getPackageDeclaration())
                .map(pkg -> pkg.getNameAsString()).filter(pkg -> pkg.equals("org.springframework.beans.factory")
                        || pkg.startsWith("org.springframework.beans.factory.")).isPresent();
        // Пользовательский invokeInitMethods может явно запускать любую реализацию, даже если
        // у локального интерфейса то же простое имя, что у контракта жизненного цикла Spring.
        if (!framework || declared != null && !lifecycleContract(contract, initialize, destroy, factory)) {
            return true;
        }
        for (Step step = previous; step != null; step = step.previous()) {
            Node incoming = step.incoming() == null ? entry : step.incoming();
            if (!destroy && incoming instanceof MethodCallExpr call && call.getNameAsString().equals("getBean")) {
                BeanAcquisition.Binding binding = graph.acquisition(call).orElse(null);
                if (binding != null) {
                    return binding.repeated().stream().anyMatch(method -> method == edge.target());
                }
            }
        }
        if (site.getScope().isPresent() && declared != null) {
            TypeDeclaration<?> receiver = ReceiverBinding.resolve(site.getScope().get(), entry, previous, graph.classes(), 8);
            MethodDeclaration concrete = ReceiverBinding.select(receiver, declared);
            if (concrete != null) {
                return concrete == edge.target();
            }
        }
        // Остаётся только динамический выбор из нескольких несвязанных кандидатов.
        return false;
    }

    public static boolean lifecycleContract(String contract, boolean initialize, boolean destroy, boolean factory) {
        return initialize && contract.equals("InitializingBean")
                || destroy && contract.equals("DisposableBean")
                || factory && (contract.equals("FactoryBean") || contract.equals("SmartFactoryBean"));
    }
}
