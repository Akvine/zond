package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Граница вызова Mockito. Вычисление аргументов заглушки по-прежнему выполняется. */
public final class TestDoubles {
    private static final DataKey<Setup> KEY = new DataKey<>() {};
    private static final Set<String> MOCKS = Set.of("Mock", "MockBean", "MockitoBean");
    private static final Set<String> STUBBERS = Set.of(
            "doReturn", "doThrow", "doNothing", "doAnswer", "doCallRealMethod");

    private static final int MAX_ALIASES = 4;
    private static final Set<String> DEFAULT_ANSWERS = Set.of("RETURNS_DEFAULTS", "RETURNS_SMART_NULLS",
            "RETURNS_MOCKS", "RETURNS_DEEP_STUBS", "RETURNS_SELF");

    public enum Action {
        USE_REAL_METHOD, ASSIGN, RESET
    }

    public record Change(Node site, Action action, String method, int arity) {
        public boolean applies(MethodCallExpr invocation) {
            if (action == Action.USE_REAL_METHOD && (!invocation.getNameAsString().equals(method)
                    || invocation.getArguments().size() != arity)) {
                return false;
            }
            Node owner = Nodes.enclosingCallable(site).orElse(null);
            if (owner != Nodes.enclosingCallable(invocation).orElse(null)) {
                // Каждый тест получает свою настройку. Общая подготовка может быть в другом методе.
                return action != Action.RESET && (!(owner instanceof MethodDeclaration other)
                        || !TestClasses.isTestMethod(other) && !Annotations.hasAny(other, Set.of("After", "AfterEach")));
            }
            return site.getEnd().isPresent() && invocation.getBegin().isPresent()
                    && site.getEnd().get().isBefore(invocation.getBegin().get())
                    && !Branches.areExclusive(site, invocation);
        }
    }

    public record Setup(boolean mocks, Map<Node, List<Change>> changes) {
        public boolean callsRealMethod(Node declaration, MethodCallExpr call) {
            boolean real = false;
            for (Change change : changes.getOrDefault(declaration, List.of())) {
                if (!change.applies(call)) {
                    continue;
                }
                if (change.action() == Action.ASSIGN) {
                    return true;
                }
                if (change.action() == Action.USE_REAL_METHOD) {
                    real = true;
                } else if (!Branches.isConditionalBefore(change.site(), call)) {
                    real = false;
                }
            }
            return real;
        }
    }

    private TestDoubles() {
    }

    public static boolean verification(MethodCallExpr call) {
        return call.getScope().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr invocation
                && verifies(invocation);
    }

    private static boolean verifies(MethodCallExpr invocation) {
        String name = invocation.getNameAsString();
        int count = invocation.getArguments().size();
        if (name.equals("verify") && count >= 1 && count <= 2) {
            return mockito(invocation) || invocation.getScope()
                    .filter(scope -> LibraryTypes.isType(scope, "org.mockito.InOrder")).isPresent();
        }
        return name.equals("should") && count <= 2
                && invocation.getScope().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr then
                && then.getNameAsString().equals("then") && then.getArguments().size() == 1
                && LibrarySymbols.on(then, "org.mockito.BDDMockito");
    }

    /** Проверяется только граница перехвата. Вложенные вызовы в аргументах по-прежнему выполняются. */
    public static boolean intercepted(MethodCallExpr call) {
        if (!(call.getScope().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr invocation)) {
            return false;
        }
        return instruction(invocation);
    }

    /** Передача ссылки в verify(executor) не передаёт управление жизненным циклом исполнителя. */
    public static boolean instruction(MethodCallExpr invocation) {
        if (invocation.getNameAsString().equals("then") && invocation.getArguments().size() == 1
                && LibrarySymbols.on(invocation, "org.mockito.BDDMockito")) {
            return true;
        }
        return verifies(invocation) || invocation.getNameAsString().equals("when")
                && invocation.getArguments().size() == 1
                && invocation.getScope().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr stubber
                && STUBBERS.contains(stubber.getNameAsString()) && mockito(stubber);
    }

    public static boolean simulated(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return false;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        if (scope instanceof MethodCallExpr) {
            return intercepted(call);
        }
        if (!scope.isNameExpr() && !(scope.isFieldAccessExpr()
                && scope.asFieldAccessExpr().getScope().isThisExpr())) {
            return false;
        }
        CompilationUnit unit = call.findCompilationUnit().orElse(null);
        if (unit == null) {
            return false;
        }
        Setup setup = setup(unit);
        if (!setup.mocks()) {
            return false;
        }
        Node declared = originalDeclaration(scope);
        if (declared == null || setup.callsRealMethod(declared, call)) {
            return false;
        }
        return mock(declared);
    }

    public static boolean simulated(MethodReferenceExpr reference) {
        String name = MethodReferences.receiverName(reference);
        if (name.isEmpty()) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(reference, name).orElse(null);
        CompilationUnit unit = reference.findCompilationUnit().orElse(null);
        return unit != null && declared != null && !setup(unit).changes().containsKey(declared) && mock(declared);
    }

    private static boolean mock(Node declared) {
        if (declared instanceof VariableDeclarator variable) {
            if (variable.getInitializer().orElse(null) instanceof MethodCallExpr factory) {
                return factory.getNameAsString().equals("mock") && mockito(factory)
                        && factory.getArguments().size() == 1;
            }
            declared = variable.getParentNode().orElse(null);
        }
        if (!(declared instanceof NodeWithAnnotations<?> annotated)) {
            return false;
        }
        for (AnnotationExpr annotation : annotated.getAnnotations()) {
            if (MOCKS.contains(annotation.getName().getIdentifier()) && defaultAnswer(annotation)) {
                return true;
            }
        }
        return false;
    }

    private static Node originalDeclaration(Expression value) {
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        for (int i = 0; i < MAX_ALIASES && declared instanceof VariableDeclarator variable; i++) {
            Expression source = variable.getInitializer().map(Nodes::unwrap).orElse(null);
            if (source == null || (!source.isNameExpr() && !source.isFieldAccessExpr())
                    || LocalTypes.stableLocal(value).isEmpty()) {
                break;
            }
            declared = LocalTypes.findDeclaration(source).orElse(null);
            value = source;
        }
        return declared;
    }

    private static boolean defaultAnswer(AnnotationExpr annotation) {
        return !annotation.isNormalAnnotationExpr() || annotation.asNormalAnnotationExpr().getPairs().stream()
                .filter(pair -> Set.of("answer", "answers", "defaultAnswer").contains(pair.getNameAsString()))
                .allMatch(pair -> DEFAULT_ANSWERS.contains(MethodCalls.receiverName(pair.getValue())));
    }

    private static boolean mockito(MethodCallExpr call) {
        return LibrarySymbols.on(call, "org.mockito.Mockito") || LibrarySymbols.on(call, "org.mockito.BDDMockito");
    }

    private static Setup setup(CompilationUnit unit) {
        synchronized (unit) {
            if (unit.containsData(KEY)) {
                return unit.getData(KEY);
            }
        }
        // Разрешение деклараций затрагивает другие файлы. Во время него не удерживаем монитор AST.
        Setup computed = inspect(unit);
        synchronized (unit) {
            if (!unit.containsData(KEY)) {
                unit.setData(KEY, computed);
            }
            return unit.getData(KEY);
        }
    }

    private static Setup inspect(CompilationUnit unit) {
        boolean possible = unit.getImports().stream().anyMatch(entry -> entry.getNameAsString().contains("mockito"))
                || unit.findFirst(AnnotationExpr.class, a -> MOCKS.contains(a.getName().getIdentifier())).isPresent()
                || unit.getTypes().stream().anyMatch(type -> type.isClassOrInterfaceDeclaration()
                        && !type.asClassOrInterfaceDeclaration().getExtendedTypes().isEmpty())
                || unit.findFirst(MethodCallExpr.class, c -> c.getNameAsString().equals("mock")).isPresent();
        if (!possible) {
            return new Setup(false, Map.of());
        }
        Map<Node, List<Change>> changes = new IdentityHashMap<>();
        unit.walk(node -> {
            if (node instanceof AssignExpr write) {
                add(changes, write.getTarget(), new Change(write, Action.ASSIGN, "", 0));
            } else if (node instanceof MethodCallExpr call) {
                inspectStubbing(call, changes);
            }
        });
        changes.replaceAll((declaration, events) -> List.copyOf(events));
        return new Setup(true, Collections.unmodifiableMap(changes));
    }

    private static void inspectStubbing(MethodCallExpr call, Map<Node, List<Change>> changes) {
        if (call.getNameAsString().equals("reset") && mockito(call)) {
            for (Expression argument : call.getArguments()) {
                add(changes, argument, new Change(call, Action.RESET, "", 0));
            }
            return;
        }
        if (!(call.getScope().orElse(null) instanceof MethodCallExpr when)
                || !when.getNameAsString().equals("when") || when.getArguments().size() != 1) {
            return;
        }
        if (call.getNameAsString().equals("thenCallRealMethod") && mockito(when)
                && when.getArgument(0) instanceof MethodCallExpr invoked) {
            invoked.getScope().ifPresent(receiver -> add(changes, receiver, new Change(call, Action.USE_REAL_METHOD,
                    invoked.getNameAsString(), invoked.getArguments().size())));
        } else if (when.getScope().orElse(null) instanceof MethodCallExpr stubber
                && stubber.getNameAsString().equals("doCallRealMethod") && mockito(stubber)) {
            add(changes, when.getArgument(0), new Change(call, Action.USE_REAL_METHOD,
                    call.getNameAsString(), call.getArguments().size()));
        }
    }

    private static void add(Map<Node, List<Change>> changes, Expression receiver, Change change) {
        Node declared = originalDeclaration(receiver);
        if (declared != null) {
            changes.computeIfAbsent(declared, ignored -> new ArrayList<>()).add(change);
        }
    }
}
