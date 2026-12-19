package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.JpaEntities;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.RepositoryEntities;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Когда удаление детей и родителя завершает метод, локальная коллекция родителя больше не читается. */
public final class AggregateRemoval {
    private static final Pattern DELETE = Pattern.compile(
            "(?i)^\\s*delete\\s+(?:from\\s+)?(\\w+)(?:\\s+(?:as\\s+)?(\\w+))?\\s+where\\s+"
                    + "(?:(\\w+)\\.)?(\\w+)\\.id\\s*=\\s*(?::(\\w+)|\\?1)\\s*$");
    private static final Set<String> LIFECYCLE = Set.of("EntityListeners", "SQLDelete", "SoftDelete");
    private static final Set<String> CALLBACKS = Set.of("PreRemove", "PostRemove", "PostLoad");
    private static final Set<String> LOG = Set.of("trace", "debug", "info");
    private final ProjectClasses classes;
    private final BulkQueryContext context;

    public AggregateRemoval(ProjectClasses classes, BulkQueryContext context) {
        this.classes = classes;
        this.context = context;
    }

    /** Исключаем только доказанную загрузку этого родителя. Другие загрузки проверяются как обычно. */
    public Set<Node> consumed(MethodDeclaration query, ClassOrInterfaceDeclaration child, MethodDeclaration caller,
                              MethodCallExpr site) {
        if (!caller.getType().isVoidType() || site.getArguments().size() != 1
                || !(site.getArgument(0) instanceof MethodCallExpr id) || !id.getNameAsString().equals("getId")
                || !id.getArguments().isEmpty() || !(id.getScope().orElse(null) instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator local)
                || !local.getType().isClassOrInterfaceType() || ConstantValues.isReassigned(local)) {
            return Set.of();
        }
        Optional<MethodCallExpr> deletion = finalDelete(site, caller);
        if (deletion.isEmpty() || !deletion.get().getArgument(0).equals(id)) {
            return Set.of();
        }
        ClassOrInterfaceDeclaration owner = classes.resolve(local.getType().asClassOrInterfaceType()).orElse(null);
        Expression receiver = deletion.get().getScope().orElseThrow();
        if (owner == null || !repositoryFor(receiver, owner) || !matches(query, child, owner)) {
            return Set.of();
        }
        Set<Node> ignored = Collections.newSetFromMap(new IdentityHashMap<>());
        VariableDeclarator origin = local;
        Expression source = local.getInitializer().orElse(null);
        if (source instanceof MethodCallExpr unwrap && unwrap.getNameAsString().equals("get")
                && unwrap.getScope().orElse(null) instanceof NameExpr container
                && LocalTypes.findDeclaration(container).orElse(null) instanceof VariableDeclarator optional
                && "Optional".equals(LocalTypes.typeName(optional.getType()))) {
            if (ConstantValues.isReassigned(optional) || !localOnly(optional, caller, unwrap, null)) {
                return Set.of();
            }
            origin = optional;
            ignored.add(unwrap);
            source = optional.getInitializer().orElse(null);
        }
        if (!(source instanceof MethodCallExpr read) || !read.getNameAsString().startsWith("find")
                || !read.getScope().filter(receiver::equals).isPresent()
                || !localOnly(local, caller, id, deletion.get().getArgument(0))) {
            return Set.of();
        }
        ignored.add(origin);
        ignored.add(local);
        ignored.add(read);
        return ignored;
    }

    public boolean repositoryFor(Expression receiver, ClassOrInterfaceDeclaration owner) {
        return context.repositoryType(receiver).filter(type -> type.getMethodsByName("deleteById").isEmpty())
                .flatMap(type -> RepositoryEntities.entityOf(type, classes)).orElse(null) == owner;
    }

    public static boolean localOnly(VariableDeclarator local, MethodDeclaration method, Expression use, Expression last) {
        for (NameExpr name : method.findAll(NameExpr.class, n -> n.getNameAsString().equals(local.getNameAsString()))) {
            if (LocalTypes.findDeclaration(name).orElse(null) != local) {
                continue;
            }
            Node parent = name.getParentNode().orElse(null);
            if (parent == use || parent == last) {
                continue;
            }
            if (parent instanceof MethodCallExpr call) {
                if (call.getScope().orElse(null) == name && call.getNameAsString().equals("isPresent")) {
                    continue;
                }
                if (LOG.contains(call.getNameAsString()) && call.getScope()
                        .filter(scope -> scope.toString().equals("logger") || scope.toString().equals("log")).isPresent()) {
                    continue;
                }
            }
            return false;
        }
        return true;
    }

    public static Optional<MethodCallExpr> finalDelete(MethodCallExpr site, MethodDeclaration method) {
        if (!(site.getParentNode().orElse(null) instanceof ExpressionStmt statement)
                || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return Optional.empty();
        }
        int size = block.getStatements().size();
        if (size < 2 || block.getStatement(size - 2) != statement
                || !(block.getStatement(size - 1) instanceof ExpressionStmt last)
                || !(last.getExpression() instanceof MethodCallExpr deletion)
                || !deletion.getNameAsString().equals("deleteById") || deletion.getArguments().size() != 1
                || deletion.getScope().isEmpty()) {
            return Optional.empty();
        }
        Statement tail = block;
        while (tail.getParentNode().orElse(null) instanceof IfStmt branch
                && branch.getParentNode().orElse(null) instanceof BlockStmt outer
                && outer.getStatement(outer.getStatements().size() - 1) == branch) {
            tail = outer;
        }
        return method.getBody().orElse(null) == tail ? Optional.of(deletion) : Optional.empty();
    }

    public boolean matches(MethodDeclaration query, ClassOrInterfaceDeclaration child, ClassOrInterfaceDeclaration owner) {
        if (query.getParameters().size() != 1 || Annotations.hasAny(owner, LIFECYCLE)
                || owner.getMethods().stream().anyMatch(method -> Annotations.hasAny(method, CALLBACKS))
                || owner.getFieldByName("id").filter(field -> Annotations.has(field, "Id")).isEmpty()) {
            return false;
        }
        String text = Queries.find(query).filter(annotation -> !Queries.isNative(annotation))
                .flatMap(Queries::text).orElse("");
        Matcher match = DELETE.matcher(text);
        if (!match.matches() || !child.getNameAsString().equals(match.group(1))
                || match.group(3) != null && !match.group(3).equals(match.group(2))) {
            return false;
        }
        String parameter = Annotations.find(query.getParameter(0), "Param")
                .flatMap(a -> Queries.member(a, "value")).flatMap(QueryTexts::constant)
                .orElse(query.getParameter(0).getNameAsString());
        String relation = match.group(4);
        if (match.group(5) != null && !match.group(5).equals(parameter)
                || child.getFieldByName(relation).filter(field -> Annotations.has(field, "ManyToOne"))
                .filter(field -> field.getElementType().isClassOrInterfaceType()
                        && classes.resolve(field.getElementType().asClassOrInterfaceType()).orElse(null) == owner).isEmpty()) {
            return false;
        }
        for (FieldDeclaration field : JpaEntities.relationFields(owner)) {
            if (context.eager(field) && field.findAll(com.github.javaparser.ast.type.ClassOrInterfaceType.class)
                    .stream().anyMatch(type -> classes.resolve(type).orElse(null) == child)) {
                return Annotations.find(field, "OneToMany")
                        .filter(annotation -> Queries.member(annotation, "cascade").isEmpty()
                                && Queries.member(annotation, "orphanRemoval").isEmpty())
                        .flatMap(annotation -> Queries.member(annotation, "mappedBy")).flatMap(QueryTexts::constant)
                        .filter(relation::equals).isPresent();
            }
        }
        return false;
    }
}
