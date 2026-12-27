package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Связывает чтения с конкретным курсором или первым аргументом конкретного RowMapper. */
public final class ResultSetReaders {
    private static final Set<String> GETTERS = Set.of(
            "getArray", "getAsciiStream", "getBigDecimal", "getBinaryStream", "getBlob", "getBoolean",
            "getByte", "getBytes", "getCharacterStream", "getClob", "getDate", "getDouble", "getFloat",
            "getInt", "getLong", "getNCharacterStream", "getNClob", "getNString", "getObject", "getRef",
            "getRowId", "getShort", "getSQLXML", "getString", "getTime", "getTimestamp", "getURL", "findColumn");
    private static final Set<String> HANDLERS = Set.of("mapRow", "extractData", "processRow");

    private static final int MAX_DEPTH = 5;
    private static final int MAX_BODIES = 32;
    private static final int MAX_ALIASES = 4;
    private final Set<Node> active = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<Read> found = new ArrayList<>();
    private int visited;

    public record Read(MethodCallExpr getter, Expression key, List<MethodCallExpr> route) {
        public boolean reachable(QueryBindingPath path) {
            return path.test(getter) && route.stream().allMatch(path::test);
        }

        public Node keySite() {
            return getter.getArgument(0) == key ? getter : key;
        }
    }

    private ResultSetReaders() {
    }

    public static Optional<Expression> queryForCursor(MethodCallExpr execute) {
        if (!execute.getNameAsString().equals("executeQuery") || execute.getScope().isEmpty()) {
            return Optional.empty();
        }
        Expression scope = Nodes.unwrap(execute.getScope().get());
        if (execute.getArguments().size() == 1 && LocalTypes.typeOf(scope).filter("Statement"::equals).isPresent()
                && JdbcReceivers.contract(scope, "Statement", "java.sql.Statement")) {
            return Optional.of(execute.getArgument(0));
        }
        if (!execute.getArguments().isEmpty()) {
            return Optional.empty();
        }
        return source(scope).filter(Expression::isMethodCallExpr).map(Expression::asMethodCallExpr)
                .filter(prepare -> DaoApi.of(prepare).orElse(null) == DaoApi.PREPARED)
                .map(prepare -> prepare.getArgument(0));
    }

    public static List<Read> cursor(MethodCallExpr execute) {
        if (execute.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().orElse(null) == execute && getter(call)) {
            return List.of(new Read(call, call.getArgument(0), List.of()));
        }
        if (!(execute.getParentNode().orElse(null) instanceof VariableDeclarator variable)) {
            return List.of();
        }
        Node scope = Nodes.enclosingCallable(variable).orElse(null);
        return scope == null ? List.of() : reads(scope, variable);
    }

    public static Optional<Expression> source(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        for (int i = 0; i < 6; i++) {
            if (value instanceof CastExpr cast) {
                value = Nodes.unwrap(cast.getExpression());
            } else if (value.isNameExpr() || value.isFieldAccessExpr()) {
                if (!(LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator variable)
                        || variable.getInitializer().isEmpty()) {
                    return Optional.empty();
                }
                if (variable.getParentNode().orElse(null) instanceof FieldDeclaration field) {
                    if (!field.isFinal()) {
                        return Optional.empty();
                    }
                } else if (LocalTypes.stableLocal(value).isEmpty()) {
                    return Optional.empty();
                }
                value = Nodes.unwrap(variable.getInitializer().get());
            } else {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }

    public static List<Read> mapper(Expression value, ProjectClasses classes) {
        if (value instanceof LambdaExpr lambda && !lambda.getParameters().isEmpty()
                && lambda.getParameters().size() <= 2) {
            return reads(lambda.getBody(), lambda.getParameter(0));
        }
        if (value instanceof MethodReferenceExpr reference) {
            List<MethodDeclaration> targets = MethodReferences.targets(reference, classes);
            if (targets.isEmpty()) {
                targets = reference.findAncestor(MethodDeclaration.class)
                        .flatMap(method -> method.findAncestor(com.github.javaparser.ast.body.TypeDeclaration.class))
                        .filter(type -> reference.getScope().isThisExpr())
                        .map(type -> type.getMethodsByName(reference.getIdentifier())).orElse(List.of());
            }
            return targets.size() == 1 ? mapperMethod(targets.getFirst()) : List.of();
        }
        if (value instanceof ObjectCreationExpr object) {
            List<MethodDeclaration> methods = object.getAnonymousClassBody()
                    .map(body -> body.stream().filter(member -> member.isMethodDeclaration())
                            .map(member -> member.asMethodDeclaration()).toList())
                    .orElseGet(() -> ProjectDeclarations.of(object)
                            .find(object.getType().getNameWithScope(), object)
                            .map(type -> type.getMethods()).orElse(List.of()));
            return methods.stream().filter(method -> HANDLERS.contains(method.getNameAsString()))
                    .flatMap(method -> mapperMethod(method).stream()).toList();
        }
        return List.of();
    }

    private static List<Read> mapperMethod(MethodDeclaration method) {
        if (method.getBody().isEmpty() || method.getParameters().isEmpty()
                || !LocalTypes.typeName(method.getParameter(0).getType()).equals("ResultSet")) {
            return List.of();
        }
        return reads(method.getBody().get(), method.getParameter(0));
    }

    private static List<Read> reads(Node body, Node variable) {
        ResultSetReaders trace = new ResultSetReaders();
        trace.follow(body, variable, Map.of(), List.of());
        return List.copyOf(trace.found);
    }

    private void follow(Node body, Node cursor, Map<Node, Expression> arguments, List<MethodCallExpr> route) {
        if (route.size() > MAX_DEPTH || visited >= MAX_BODIES || ConstantValues.isReassigned(cursor)
                || !active.add(cursor)) {
            return;
        }
        visited++;
        try {
            for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
                if (getter(call) && sameCursor(call.getScope().orElseThrow(), cursor)) {
                    found.add(new Read(call, argument(call.getArgument(0), arguments), route));
                }
                if (route.size() == MAX_DEPTH || visited >= MAX_BODIES) {
                    continue;
                }
                for (int i = 0; i < call.getArguments().size(); i++) {
                    if (sameCursor(call.getArgument(i), cursor)) {
                        delegate(call, i, arguments, route);
                    }
                }
            }
        } finally {
            active.remove(cursor);
        }
    }

    private void delegate(MethodCallExpr call, int index, Map<Node, Expression> arguments,
                          List<MethodCallExpr> route) {
        MethodDeclaration target = helper(call);
        if (target == null || target.getBody().isEmpty() || target.getParameters().size() != call.getArguments().size()
                || !LocalTypes.typeName(target.getParameter(index).getType()).equals("ResultSet")) {
            return;
        }
        Map<Node, Expression> bindings = new IdentityHashMap<>();
        for (int i = 0; i < call.getArguments().size(); i++) {
            Parameter formal = target.getParameter(i);
            if (!formal.isVarArgs() && !ConstantValues.isReassigned(formal)) {
                bindings.put(formal, argument(call.getArgument(i), arguments));
            }
        }
        List<MethodCallExpr> path = new ArrayList<>(route);
        path.add(call);
        follow(target.getBody().get(), target.getParameter(index), bindings, List.copyOf(path));
    }

    private static Expression argument(Expression key, Map<Node, Expression> arguments) {
        if (arguments.isEmpty()) {
            return key;
        }
        return LocalTypes.findDeclaration(key).map(arguments::get).orElse(key);
    }

    private static boolean sameCursor(Expression expression, Node cursor) {
        Expression value = Nodes.unwrap(expression);
        for (int i = 0; i <= MAX_ALIASES && value.isNameExpr(); i++) {
            Node declared = LocalTypes.findDeclaration(value).orElse(null);
            if (declared == cursor) {
                return true;
            }
            if (!(declared instanceof VariableDeclarator alias) || alias.getInitializer().isEmpty()
                    || LocalTypes.stableLocal(value).isEmpty()) {
                return false;
            }
            value = Nodes.unwrap(alias.getInitializer().get());
        }
        return false;
    }

    // Вызов виртуальной реализации без однозначного тела оставляем без вывода.
    private static MethodDeclaration helper(MethodCallExpr call) {
        MethodDeclaration target = Types.declaration(call).orElse(null);
        if (target == null && (call.getScope().isEmpty() || call.getScope().get().isThisExpr())) {
            ClassOrInterfaceDeclaration owner = call.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
            if (owner == null || !owner.getExtendedTypes().isEmpty()) {
                return null;
            }
            List<MethodDeclaration> matching = DeclaredMembers.of(owner).methods(call.getNameAsString()).stream()
                    .filter(method -> ReturnContracts.accepts(method, call.getArguments().size())).toList();
            target = matching.size() == 1 ? matching.getFirst() : null;
        }
        if (target != null && (target.isStatic() || target.isFinal() || target.isPrivate()
                || target.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner && owner.isFinal())) {
            return target;
        }
        return null;
    }

    public static boolean getter(MethodCallExpr call) {
        return !call.getArguments().isEmpty() && call.getScope().isPresent() && GETTERS.contains(call.getNameAsString());
    }
}
