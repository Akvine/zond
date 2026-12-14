package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.ConstantOperations.number;
import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import com.github.javaparser.ast.type.Type;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ServiceBoundaries {
    public enum Kind {
        BEAN_DEPENDENCY_BEFORE_INJECTION,
        RETRY_ADVICE_INSIDE_TRANSACTION,
        CIRCULAR_PROPERTY_REFERENCE,
        REMOTE_EFFECT_AFTER_ROLLBACK,
        KAFKA_OFFSET_BEFORE_PROCESSING,
        CACHE_PUT_ON_ROLLBACK,
        REST_CLIENT_CONTRACT_MISMATCH,
        INVALID_MAPPING_PATH,
        INVALID_LIBRARY_ARGUMENT
    }

    private static final Set<String> INJECTION =
            Set.of("Autowired", "Inject", "Resource", "Value", "PersistenceContext");
    private static final Pattern REFERENCE = Pattern.compile("\\$\\{([\\w.\\-]+)}");
    private static final Set<String> RUNTIME = Set.of(
            "RuntimeException",
            "IllegalArgumentException",
            "IllegalStateException",
            "UnsupportedOperationException",
            "ArithmeticException",
            "NullPointerException");
    private final Review scan;
    private final SpringConditions conditions;
    private final Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());

    private ServiceBoundaries(Review scan) {
        this.scan = scan;
        this.conditions = SpringConditions.of(scan.context());
    }

    public static void inspect(Review scan, Kind kind) {
        ServiceBoundaries flow = new ServiceBoundaries(scan);
        switch (kind) {
            case BEAN_DEPENDENCY_BEFORE_INJECTION -> flow.injection();
            case RETRY_ADVICE_INSIDE_TRANSACTION -> flow.order();
            case CIRCULAR_PROPERTY_REFERENCE -> flow.properties();
            case REMOTE_EFFECT_AFTER_ROLLBACK -> scan.methods()
                    .filter(m -> m.getBody().isPresent() && TransactionScopes.isTransactional(m))
                    .forEach(flow::external);
            case KAFKA_OFFSET_BEFORE_PROCESSING -> scan.calls("commitSync", "commitAsync")
                    .forEach(flow::offset);
            case CACHE_PUT_ON_ROLLBACK -> scan.methods()
                    .filter(m -> Annotations.has(m, "CachePut") && TransactionScopes.isTransactional(m))
                    .forEach(flow::cache);
            case REST_CLIENT_CONTRACT_MISMATCH -> HttpContracts.inspect(scan);
            case INVALID_MAPPING_PATH -> scan.classes().all().stream()
                    .filter(c -> Annotations.has(c, "Mapper"))
                    .flatMap(t -> t.getMethods().stream())
                    .forEach(flow::mapping);
            case INVALID_LIBRARY_ARGUMENT -> scan.calls(
                            "checkIndex",
                            "checkFromToIndex",
                            "checkFromIndexSize",
                            "nextInt",
                            "nextLong",
                            "of",
                            "repeat",
                            "limit",
                            "skip",
                            "newFixedThreadPool",
                            "newWorkStealingPool")
                    .forEach(flow::contract);
        }
    }

    private void issue(Node first, Node site, String detail) {
        if (!reported.add(site)) {
            return;
        }
        if (scan.explainPaths() && first != site) {
            scan.report(site, detail, List.of(scan.step(first, "начало операции", 0), scan.step(site, detail, 0)));
        } else {
            scan.report(site, detail);
        }
    }

    private void injection() {
        for (ClassOrInterfaceDeclaration type : scan.classes().all()) {
            if (!SpringBeans.isBean(type) || conditions.match(type) == SpringConditions.Match.NO) {
                continue;
            }
            for (FieldDeclaration field : type.getFields()) {
                if (field.isStatic() || field.isFinal() || !Annotations.hasAny(field, INJECTION)) {
                    continue;
                }
                for (VariableDeclarator v : field.getVariables()) {
                    if (v.getInitializer().isPresent() || v.getType().isPrimitiveType()) {
                        continue;
                    }
                    for (ConstructorDeclaration ctor : type.getConstructors()) {
                        if (ctor.getBody()
                                .findFirst(
                                        ExplicitConstructorInvocationStmt.class,
                                        ExplicitConstructorInvocationStmt::isThis)
                                .isPresent()) {
                            continue;
                        }
                        startup(ctor.getBody(), v, ctor, 0, Collections.newSetFromMap(new IdentityHashMap<>()));
                    }
                    for (BodyDeclaration<?> init : type.getMembers()) {
                        if (init instanceof InitializerDeclaration block && !block.isStatic()) {
                            startup(block.getBody(), v, block, 0, Collections.newSetFromMap(new IdentityHashMap<>()));
                        }
                    }
                }
            }
        }
    }

    private void startup(BlockStmt body, VariableDeclarator v, Node root, int depth, Set<Node> seen) {
        if (depth > 5 || !seen.add(body) || seen.size() > 64) {
            return;
        }
        for (Statement statement : body.getStatements()) {
            if (statement
                    .findFirst(
                            AssignExpr.class,
                            a -> LocalTypes.findDeclaration(a.getTarget()).orElse(null) == v)
                    .isPresent()) {
                break;
            }
            if (!(statement instanceof ExpressionStmt)) {
                continue;
            }
            for (MethodCallExpr c : statement.findAll(MethodCallExpr.class)) {
                if (CodeContexts.isDeferred(c)
                        || c.findAncestor(ConditionalExpr.class).isPresent()
                        || c.findAncestor(BinaryExpr.class).isPresent()) {
                    continue;
                }
                if (c.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == v) {
                    issue(
                            root,
                            c,
                            "Поле " + v.getNameAsString()
                                    + " ещё не внедрено. Используйте параметр конструктора или @PostConstruct");
                } else if (TransactionScopes.selfCall(c)) {
                    ClassOrInterfaceDeclaration type =
                            v.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
                    if (type == null) {
                        continue;
                    }
                    List<MethodDeclaration> methods = type.getMethodsByName(c.getNameAsString()).stream()
                            .filter(m ->
                                    m.getParameters().size() == c.getArguments().size() && !m.isStatic())
                            .toList();
                    if (methods.size() == 1) {
                        methods.getFirst().getBody().ifPresent(b -> startup(b, v, root, depth + 1, seen));
                    }
                }
            }
        }
    }

    private Optional<Integer> advice(String annotation) {
        List<String> values = scan.classes().all().stream()
                .filter(t -> conditions.match(t) == SpringConditions.Match.YES)
                .filter(t -> Annotations.has(t, annotation))
                .map(t -> annotation(t, annotation, "order"))
                .distinct()
                .toList();
        if (values.size() != 1 || !values.getFirst().matches("-?[0-9]{1,9}")) {
            return Optional.empty();
        }
        return Optional.of(Integer.parseInt(values.getFirst()));
    }

    private void order() {
        Optional<Integer> tx = advice("EnableTransactionManagement");
        Optional<Integer> retry = advice("EnableRetry");
        if (tx.isEmpty() || retry.isEmpty() || tx.get() >= retry.get()) {
            return;
        }
        scan.methods()
                .filter(m -> m.isPublic()
                        && !m.isStatic()
                        && !m.isFinal()
                        && Annotations.has(m, "Retryable")
                        && TransactionScopes.isTransactional(m)
                        && !"1".equals(annotation(m, "Retryable", "maxAttempts"))
                        && TransactionFacts.writePath(scan, m, 5).isPresent())
                .forEach(m -> scan.report(
                        m,
                        "Транзакционный аспект с order=" + tx.get() + " окружает retry с order=" + retry.get()
                                + ". Ошибка предыдущей попытки может оставить общую транзакцию в rollback-only"));
    }

    private void properties() {
        if (scan.context().configFiles().isEmpty()) {
            return;
        }
        for (ClassOrInterfaceDeclaration type : scan.classes().all()) {
            if (!SpringBeans.isBean(type) || conditions.match(type) == SpringConditions.Match.NO) {
                continue;
            }
            for (FieldDeclaration field : type.getFields()) {
                String text = annotation(field, "Value", "value");
                LinkedHashSet<String> visited = new LinkedHashSet<String>();
                for (int i = 0; i < 32; i++) {
                    Matcher match = REFERENCE.matcher(text);
                    if (!match.matches()) {
                        break;
                    }
                    String key = match.group(1);
                    if (!visited.add(key)) {
                        scan.report(field, "Цепочка обязательных свойств " + String.join(" → ", visited) + " → " + key);
                        break;
                    }
                    text = scan.setting(key).orElse("");
                }
            }
        }
    }

    private boolean remote(MethodCallExpr call) {
        if (Set.of("RestTemplate", "RestOperations").contains(receiverType(call))
                && named(call, "postForEntity", "postForObject", "put", "delete", "patchForObject")) {
            return true;
        }
        MethodDeclaration method =
                scan.graph().declarationOf(call).or(() -> target(scan, call)).orElse(null);
        if (method == null) {
            return false;
        }
        return method.getParentNode()
                        .filter(n -> n instanceof ClassOrInterfaceDeclaration c && Annotations.has(c, "FeignClient"))
                        .isPresent()
                && Mappings.find(method)
                        .map(Mappings::httpMethod)
                        .filter(Set.of("POST", "DELETE", "PUT", "PATCH")::contains)
                        .isPresent();
    }

    private void external(MethodDeclaration m) {
        AnnotationExpr tx = TransactionalAnnotations.transactionOf(m).orElse(null);
        if (tx == null
                || !member(tx, "noRollbackFor").isEmpty()
                || !member(tx, "noRollbackForClassName").isEmpty()) {
            return;
        }
        if (m.findFirst(ThrowStmt.class).isEmpty()) {
            return;
        }
        BlockStmt body = m.getBody().orElseThrow();
        Map<MethodCallExpr, Integer> positions = new IdentityHashMap<>();
        List<MethodCallExpr> effects = new ArrayList<>();
        MethodIR.of(body).propagate(-1, (ins, prior) -> {
            if (ins.node() instanceof ThrowStmt fail
                    && fail.getExpression() instanceof ObjectCreationExpr error
                    && prior >= 0
                    && fail.findAncestor(TryStmt.class).isEmpty()) {
                MethodCallExpr effect = effects.get(prior);
                String name = error.getType().getNameAsString();
                if (RUNTIME.contains(name) || TransactionalAnnotations.coversChecked(tx, m, name)) {
                    issue(
                            effect,
                            fail,
                            "После "
                                    + effect.getNameAsString()
                                    + " локальный откат при "
                                    + name
                                    + " не отменит удалённую операцию.");
                }
                return Set.of();
            }
            if (!(ins.node() instanceof Expression)) {
                return Set.of(prior);
            }
            int current = prior;
            for (MethodCallExpr c : ins.calls()) {
                if (CodeContexts.isDeferred(c)
                        || c.findAncestor(ConditionalExpr.class).isPresent()
                        || c.findAncestor(BinaryExpr.class).isPresent()
                        || method(c).orElse(null) != m) {
                    continue;
                }
                if (remote(c)) {
                    current = positions.computeIfAbsent(c, k -> {
                        effects.add(k);
                        return effects.size() - 1;
                    });
                }
                if (named(c, "compensate", "cancel", "refund", "revert")) {
                    current = -1;
                }
            }
            return Set.of(current);
        });
    }

    private void offset(MethodCallExpr c) {
        if (!Set.of("Consumer", "KafkaConsumer").contains(receiverType(c))
                || !c.getArguments().isEmpty()
                || CodeContexts.isDeferred(c)) {
            return;
        }
        BlockStmt block = c.findAncestor(BlockStmt.class).orElse(null);
        if (block == null) {
            return;
        }
        boolean listener =
                method(c).filter(m -> Annotations.has(m, "KafkaListener")).isPresent();
        if (!listener
                && block.findAll(MethodCallExpr.class).stream()
                        .noneMatch(p -> named(p, "poll") && sameReceiver(p, c) && before(p, c))) {
            return;
        }
        for (MethodCallExpr w : inside(block).toList()) {
            if (!before(c, w)
                    || CodeContexts.isDeferred(w)
                    || w.findAncestor(BlockStmt.class).orElse(null) != block) {
                continue;
            }
            if (named(w, "poll") && sameReceiver(w, c)) {
                return;
            }
            if (writes(w)
                    || remote(w)
                    || named(w, "charge", "debit")
                    || target(scan, w)
                            .filter(t -> TransactionFacts.writePath(scan, t, 4).isPresent())
                            .isPresent()) {
                issue(
                        c,
                        w,
                        "После " + c.getNameAsString() + " сбой при " + w.getNameAsString()
                                + " может привести к пропуску сообщения");
                return;
            }
        }
    }

    private void cache(MethodDeclaration m) {
        if (m.getType().isVoidType()
                || !annotation(m, "CachePut", "unless").isBlank()
                || !annotation(m, "CachePut", "condition").isBlank()) {
            return;
        }
        for (MethodCallExpr call : inside(m)
                .filter(c -> named(c, "setRollbackOnly") && !CodeContexts.isDeferred(c))
                .toList()) {
            if (!(call.getScope().orElse(null) instanceof MethodCallExpr scope)
                    || !named(scope, "currentTransactionStatus")
                    || !receiver(scope).endsWith("TransactionAspectSupport")) {
                continue;
            }
            BlockStmt block = call.findAncestor(BlockStmt.class).orElse(null);
            if (block != null
                    && block.getStatements().stream().anyMatch(s -> s instanceof ReturnStmt ret && before(call, ret))) {
                issue(
                        m,
                        call,
                        "Нормальный возврат из @CachePut после setRollbackOnly. Проверьте синхронизацию кеша с коммитом");
            }
        }
    }

    private void mapping(MethodDeclaration m) {
        if (m.getParameters().size() != 1
                || !m.getParameter(0).getType().isClassOrInterfaceType()
                || !m.getType().isClassOrInterfaceType()
                || m.getBody().isPresent()) {
            return;
        }
        for (AnnotationExpr a : m.getAnnotations()) {
            if (!a.getName().getIdentifier().equals("Mapping") || "true".equals(member(a, "ignore"))) {
                continue;
            }
            for (String key : List.of("source", "target")) {
                List<Expression> expr = AnnotationValues.expressions(a, Set.of(key));
                if (expr.size() != 1 || !(expr.getFirst() instanceof StringLiteralExpr s)) {
                    continue;
                }
                Type type =
                        key.equals("target") ? m.getType() : m.getParameter(0).getType();
                ClassOrInterfaceDeclaration current =
                        scan.classes().resolve(type.asClassOrInterfaceType()).orElse(null);
                String path = s.asString();
                String prefix = m.getParameter(0).getNameAsString() + ".";
                if (key.equals("source") && path.startsWith(prefix)) {
                    path = path.substring(prefix.length());
                }
                if (key.equals("source") && path.equals(m.getParameter(0).getNameAsString())) {
                    continue;
                }
                for (String name : path.split("\\.")) {
                    if (current == null
                            || name.isEmpty()
                            || current.isInterface()
                            || !current.getExtendedTypes().isEmpty()
                            || !current.getImplementedTypes().isEmpty()) {
                        break;
                    }
                    FieldDeclaration field = current.getFieldByName(name).orElse(null);
                    if (field == null) {
                        String suffix = Character.toUpperCase(name.charAt(0)) + name.substring(1);
                        if (current.getMethodsByName("get" + suffix).isEmpty()
                                && current.getMethodsByName("is" + suffix).isEmpty()
                                && current.getMethodsByName("set" + suffix).isEmpty()
                                && current.getMethodsByName(name).isEmpty()
                                && !Annotations.hasAny(
                                        current, Set.of("Builder", "SuperBuilder", "Accessors", "Delegate"))) {
                            issue(
                                    m,
                                    a,
                                    "В "
                                            + current.getNameAsString()
                                            + " нет свойства "
                                            + name
                                            + " для "
                                            + key
                                            + "="
                                            + path);
                        }
                        break;
                    }
                    Type ft = field.getElementType();
                    current = ft.isClassOrInterfaceType()
                            ? scan.classes()
                                    .resolve(ft.asClassOrInterfaceType())
                                    .orElse(null)
                            : null;
                }
            }
        }
    }

    private void contract(MethodCallExpr call) {
        int count = call.getArguments().size();
        if (count == 0 || count > 3 || call.getScope().isEmpty()) {
            return;
        }
        String name = call.getNameAsString();
        String owner = receiver(call);
        Long a = number(call.getArgument(0));
        if (a == null) {
            return;
        }
        boolean invalid = false;
        if (Set.of("Objects", "java.util.Objects").contains(owner)) {
            if (count == 2 && name.equals("checkIndex")) {
                Long size = number(call.getArgument(1));
                invalid = a < 0 || size != null && a >= size;
            } else if (count == 3 && named(call, "checkFromToIndex", "checkFromIndexSize")) {
                Long b = number(call.getArgument(1)), size = number(call.getArgument(2));
                invalid = a < 0
                        || b != null
                                && size != null
                                && (name.equals("checkFromToIndex")
                                        ? b < a || b > size
                                        : b < 0 || size < 0 || a > size - b);
            }
        } else if (count == 1
                && named(call, "newFixedThreadPool", "newWorkStealingPool")
                && Set.of("Executors", "java.util.concurrent.Executors").contains(owner)) {
            invalid = a <= 0;
        } else if (named(call, "nextInt", "nextLong")
                && Set.of("Random", "ThreadLocalRandom", "SplittableRandom", "RandomGenerator", "SecureRandom")
                        .contains(receiverType(call))) {
            if (count == 1) {
                invalid = a <= 0;
            }
            if (count == 2 && number(call.getArgument(1)) != null) {
                invalid = a >= number(call.getArgument(1));
            }
        } else if (count == 1
                && named(call, "repeat")
                && (receiverType(call).equals("String") || call.getScope().get().isStringLiteralExpr())) {
            invalid = a < 0;
        } else if (count == 1
                && named(call, "limit", "skip")
                && Set.of("Stream", "IntStream", "LongStream", "DoubleStream").contains(receiverType(call))) {
            invalid = a < 0;
        } else if (count == 3
                && named(call, "of")
                && Set.of("LocalDate", "java.time.LocalDate").contains(owner)) {
            Long month = number(call.getArgument(1)), day = number(call.getArgument(2));
            if (month != null && day != null) {
                try {
                    java.time.LocalDate.of(Math.toIntExact(a), Math.toIntExact(month), Math.toIntExact(day));
                } catch (java.time.DateTimeException | ArithmeticException ex) {
                    invalid = true;
                }
            }
        }
        if (invalid) {
            scan.report(call, "Некорректные константные аргументы " + name + "()");
        }
    }
}
