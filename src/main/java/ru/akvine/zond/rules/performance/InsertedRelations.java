package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.util.StringUtils;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule.Project;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule.Relation;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** При persist Hibernate сохраняет новый экземпляр, а merge может вернуть объект с ленивыми связями. */
public final class InsertedRelations {
    private static final Set<String> STORES = Set.of("JpaRepository", "CrudRepository", "ListCrudRepository");
    private static final Set<String> PROXY_CALLS = Set.of("getReference", "getReferenceById", "getOne", "getById");

    private InsertedRelations() {
    }

    public static boolean initialized(Node site, Relation relation, Project project) {
        Expression value;
        boolean many;
        if (site instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("new")
                && reference.getParentNode().orElse(null) instanceof MethodCallExpr map
                && map.getNameAsString().equals("map") && map.getScope().orElse(null) instanceof MethodCallExpr stream
                && stream.getNameAsString().equals("stream") && stream.getScope().isPresent()) {
            value = stream.getScope().get();
            many = true;
        } else if (site instanceof ObjectCreationExpr dto && dto.getArguments().size() == 1) {
            value = dto.getArgument(0);
            many = false;
        } else {
            return false;
        }
        Expression source = LocalTypes.stableLocal(value).flatMap(VariableDeclarator::getInitializer).orElse(value);
        if (!(source instanceof MethodCallExpr save) || save.getArguments().size() != 1
                || !(many ? Set.of("saveAll", "saveAllAndFlush") : Set.of("save", "saveAndFlush"))
                .contains(save.getNameAsString())) {
            return false;
        }
        ClassOrInterfaceDeclaration repository = save.getScope().flatMap(LocalTypes::typeOf)
                .flatMap(project.classes()::find).orElse(null);
        ClassOrInterfaceDeclaration entity = project.classes().find(relation.entity()).orElse(null);
        if (repository == null || !repository.isInterface() || !repository.getMethodsByName(save.getNameAsString()).isEmpty()
                || repository.getExtendedTypes().stream().noneMatch(type -> STORES.contains(type.getNameAsString())
                && type.getTypeArguments().filter(args -> !args.isEmpty()
                && LocalTypes.typeName(args.get(0)).equals(relation.entity())).isPresent())
                || entity == null || !entity.getConstructors().isEmpty()
                || entity.getImplementedTypes().stream().anyMatch(type -> type.getNameAsString().equals("Persistable"))
                || entity.getMethods().stream().anyMatch(method -> Annotations.has(method, "PrePersist")
                || Annotations.has(method, "PostPersist") || method.getNameAsString().equals("isNew"))) {
            return false;
        }
        for (FieldDeclaration field : entity.getFields()) {
            if (Annotations.has(field, "Id") && Annotations.has(field, "GeneratedValue")
                    && field.getVariables().size() == 1 && field.getVariable(0).getInitializer().isEmpty()
                    && !field.getVariable(0).getType().isPrimitiveType()) {
                NewEntity model = new NewEntity(entity, field.getVariable(0).getNameAsString(), relation.field(), project.graph());
                return many ? model.collection(save.getArgument(0), project.graph(), true)
                        : model.fresh(save.getArgument(0));
            }
        }
        return false;
    }

    public record NewEntity(ClassOrInterfaceDeclaration type, String key, String field, CallGraph graph) {
        public boolean collection(Expression value, CallGraph graph, boolean followCaller) {
            Node binding = LocalTypes.findDeclaration(value).orElse(null);
            if (followCaller && binding instanceof Parameter parameter
                    && parameter.getParentNode().orElse(null) instanceof MethodDeclaration method
                    && method.getParameters().size() == 1 && method.getBody().isPresent()
                    && references(method.getBody().get(), parameter, parameter.getNameAsString()).size() == 1) {
                List<CallGraph.Call> callers = graph.callsTo(method);
                return !callers.isEmpty() && callers.stream().allMatch(call -> call.site().getArguments().size() == 1
                        && collection(call.site().getArgument(0), graph, false));
            }
            if (!(binding instanceof VariableDeclarator list) || LocalTypes.stableLocal(value).isEmpty()
                    || list.getInitializer().isEmpty() || list.findAncestor(BlockStmt.class).isEmpty()) {
                return false;
            }
            Expression init = list.getInitializer().get();
            List<NameExpr> uses = references(list.findAncestor(BlockStmt.class).orElseThrow(), list, list.getNameAsString());
            if (init instanceof MethodCallExpr terminal && terminal.getNameAsString().equals("toList")
                    && terminal.getScope().orElse(null) instanceof MethodCallExpr map && map.getNameAsString().equals("map")
                    && map.getArguments().size() == 1 && map.getArgument(0) instanceof LambdaExpr lambda && uses.size() == 1) {
                if (lambda.getExpressionBody().isPresent()) {
                    return fresh(lambda.getExpressionBody().get());
                }
                List<ReturnStmt> returns = lambda.getBody().findAll(ReturnStmt.class);
                return !returns.isEmpty() && returns.stream().allMatch(exit -> exit.getExpression().filter(this::fresh).isPresent());
            }
            if (!(init instanceof ObjectCreationExpr empty) || !empty.getType().getNameAsString().equals("ArrayList")
                    || !empty.getArguments().isEmpty() || empty.getAnonymousClassBody().isPresent() || uses.size() < 2) {
                return false;
            }
            for (NameExpr use : uses) {
                if (use != value && (!(use.getParentNode().orElse(null) instanceof MethodCallExpr add)
                        || !add.getNameAsString().equals("add") || add.getScope().orElse(null) != use
                        || add.getArguments().size() != 1 || !fresh(add.getArgument(0)))) {
                    return false;
                }
            }
            return true;
        }

        public boolean fresh(Expression value) {
            Expression init = value;
            VariableDeclarator variable = LocalTypes.stableLocal(value).orElse(null);
            if (variable != null) {
                BlockStmt scope = variable.findAncestor(BlockStmt.class).orElse(null);
                if (scope == null || variable.getInitializer().isEmpty()) {
                    return false;
                }
                for (NameExpr use : references(scope, variable, variable.getNameAsString())) {
                    if (use == value) {
                        continue;
                    }
                    if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                            || call.getScope().orElse(null) != use || !setter(call)
                            || !(call.getParentNode().orElse(null) instanceof ExpressionStmt)) {
                        return false;
                    }
                }
                init = variable.getInitializer().get();
            }
            while (init instanceof MethodCallExpr call && setter(call) && call.getScope().isPresent()) {
                init = call.getScope().get();
            }
            return init instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isEmpty()
                    && creation.getArguments().isEmpty() && creation.getType().getNameAsString().equals(type.getNameAsString());
        }

        public boolean setter(MethodCallExpr call) {
            String name = call.getNameAsString();
            if (!name.startsWith("set") || call.getArguments().size() != 1 || name.equals("set" + StringUtils.capitalize(key))
                    || !type.getMethodsByName(name).isEmpty()) {
                return false;
            }
            if (!name.equals("set" + StringUtils.capitalize(field))) {
                return true;
            }
            Expression linked = call.getArgument(0);
            if (linked.isNullLiteralExpr() || linked.isObjectCreationExpr()
                    || LoadedEntitySelection.loaded(linked, call, graph)) {
                return true;
            }
            VariableDeclarator local = LocalTypes.stableLocal(linked).orElse(null);
            if (local == null) {
                return false;
            }
            if (local.getParentNode().flatMap(Node::getParentNode).orElse(null) instanceof ForEachStmt loop) {
                return loop.getIterable().isNameExpr() && LocalTypes.findDeclaration(loop.getIterable())
                        .filter(Parameter.class::isInstance).isPresent();
            }
            return local.getInitializer().filter(MethodCallExpr.class::isInstance).map(MethodCallExpr.class::cast)
                    .filter(load -> !PROXY_CALLS.contains(load.getNameAsString()))
                    .filter(load -> load.getNameAsString().startsWith("find") || load.getNameAsString().startsWith("verify"))
                    .filter(load -> Nodes.enclosingLoop(call).filter(loop -> Nodes.isInside(load, loop)).isEmpty()).isPresent();
        }

        public List<NameExpr> references(Node scope, Node declaration, String name) {
            return scope.findAll(NameExpr.class, use -> name.equals(use.getNameAsString())
                    && LocalTypes.findDeclaration(use).orElse(null) == declaration);
        }
    }

    /** Два последовательных присваивания из одной связи читают её в рамках одной итерации. */
    public static boolean alreadyRead(Node site, Relation relation) {
        if (!(site instanceof MethodCallExpr getter) || !getter.getNameAsString().equals("get" + StringUtils.capitalize(relation.field()))
                || getter.getScope().isEmpty() || !(getter.getParentNode().orElse(null) instanceof MethodCallExpr read)
                || !read.getArguments().isEmpty() || !read.getNameAsString().startsWith("get")
                || !(read.getParentNode().orElse(null) instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr declaration)
                || declaration.getVariables().size() != 1
                || !(declaration.getParentNode().orElse(null) instanceof ExpressionStmt current)
                || !(current.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        Node binding = LocalTypes.findDeclaration(getter.getScope().get()).orElse(null);
        for (int i = 1; binding != null && i < block.getStatements().size(); i++) {
            if (block.getStatement(i) != current) {
                continue;
            }
            Statement before = block.getStatement(i - 1);
            return before instanceof ExpressionStmt statement && statement.getExpression() instanceof VariableDeclarationExpr vars
                    && vars.getVariables().size() == 1 && vars.getVariable(0).getInitializer().orElse(null) instanceof MethodCallExpr first
                    && first.getArguments().isEmpty() && first.getNameAsString().startsWith("get")
                    && !first.getNameAsString().equals("getId")
                    && first.getScope().orElse(null) instanceof MethodCallExpr previous && previous.getArguments().isEmpty()
                    && previous.getNameAsString().equals(getter.getNameAsString())
                    && previous.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == binding;
        }
        return false;
    }
}
