package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Optional;
import java.util.Set;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlTokens;

/** Сопоставление Session, EntityManager, буквального имени HQL и типа из выражения Foo.class. */
public final class OrmCalls {
    private static final Set<String> BY_ID = Set.of("get", "find", "load", "getReference");
    private static final Set<String> QUERIES = Set.of("createQuery", "createSelectionQuery", "createMutationQuery");

    private OrmCalls() {
    }

    public static boolean readsKey(MethodCallExpr call) {
        return BY_ID.contains(call.getNameAsString()) && call.getArguments().size() >= 2
                && Nodes.unwrap(call.getArgument(0)) instanceof ClassExpr;
    }

    public static Optional<ClassOrInterfaceDeclaration> target(MethodCallExpr call, HibernateMappings mappings) {
        if (readsKey(call)) {
            ClassExpr literal = Nodes.unwrap(call.getArgument(0)).asClassExpr();
            return literal.getType().toClassOrInterfaceType().flatMap(mappings.classes()::resolve)
                    .filter(entity -> HibernateMappings.jpa(entity, "Entity").isPresent());
        }
        if (!QUERIES.contains(call.getNameAsString()) || call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        return QueryTexts.constant(call.getArgument(0)).flatMap(hql -> root(hql, mappings, false));
    }

    public static Optional<ClassOrInterfaceDeclaration> root(String hql, HibernateMappings mappings, boolean deletion) {
        SqlTokens tokens = SqlTokens.parse(hql);
        if (!tokens.singleStatement() || deletion && !tokens.is(0, "delete")) {
            return Optional.empty();
        }
        int from = tokens.find(0, 0, "from");
        int first = from < 0 && (tokens.is(0, "delete") || tokens.is(0, "update")) ? 1 : from + 1;
        if (!tokens.identifier(first)) {
            return Optional.empty();
        }
        int last = tokens.qualifiedNameEnd(first);
        String name = hql.substring(tokens.tokens().get(first).start(), tokens.tokens().get(last).end());
        if (first != last) {
            return mappings.classes().find(name.substring(name.lastIndexOf('.') + 1)).filter(type -> type.getFullyQualifiedName().filter(name::equals).isPresent());
        }
        return mappings.byEntityName(name);
    }

    public static Node session(MethodCallExpr call) {
        return call.getScope().map(scope -> session(scope, 5)).orElse(null);
    }

    private static Node session(Expression scope, int depth) {
        Expression receiver = Nodes.unwrap(scope);
        if (depth == 0) {
            return null;
        }
        if (receiver instanceof MethodCallExpr unwrap && unwrap.getNameAsString().equals("unwrap")
                && unwrap.getArguments().size() == 1 && unwrap.getArgument(0) instanceof ClassExpr literal
                && LibraryTypes.isType(literal.getType(), "org.hibernate.Session")) {
            return unwrap.getScope().map(owner -> session(owner, depth - 1)).orElse(null);
        }
        Node declared = LocalTypes.findDeclaration(receiver).orElse(null);
        if (declared == null || ConstantValues.isReassigned(declared)) {
            return null;
        }
        if (declared instanceof VariableDeclarator variable && variable.getInitializer().isPresent()) {
            Node initial = session(variable.getInitializer().get(), depth - 1);
            if (initial != null) {
                return initial;
            }
        }
        if (LibraryTypes.isType(receiver, "org.hibernate.Session")
                || LibraryTypes.isType(receiver, "jakarta.persistence.EntityManager")
                || LibraryTypes.isType(receiver, "javax.persistence.EntityManager")) {
            return declared;
        }
        return null;
    }
}
