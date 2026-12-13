package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.rules.support.*;

import java.util.*;

/** Обратный срез включений между присваиваниями, аргументами и результатами.
 * Для виртуального вызова нужен общий конкретный тип всех достигающих мест создания. */
final class AllocationFlow {
    private record Frame(MethodDeclaration method, MethodCallExpr call, Frame parent, int depth) {}
    private record Load(String owner, String field) {}
    private record Pending(Expression expr, Frame frame, List<Load> loads) {
        Pending read(Expression base, Frame context, String owner, String field) {
            List<Load> path = new ArrayList<>();
            path.add(new Load(owner,field));
            path.addAll(loads);
            return new Pending(base,context,List.copyOf(path));
        }
    }
    private final CallGraph graph;
    private final ProjectClasses classes;
    private final java.util.function.Function<ObjectCreationExpr,Map<String,Integer>> constructors;
    private final Map<Expression,Optional<String>> cache = new IdentityHashMap<>();
    private final Map<MethodDeclaration,List<Expression>> returns = new IdentityHashMap<>();

    AllocationFlow(CallGraph graph,ProjectClasses classes,
                   java.util.function.Function<ObjectCreationExpr,Map<String,Integer>> constructors) {
        this.graph = graph;
        this.classes = classes;
        this.constructors = constructors;
    }

    String runtimeType(Expression expression) {
        return cache.computeIfAbsent(expression,e -> Optional.ofNullable(solve(e))).orElse(null);
    }

    private String solve(Expression start) {
        var queue = new ArrayDeque<Pending>();
        var seen = new IdentityHashMap<Frame,Map<List<Load>,Set<Expression>>>();
        var sites = Collections.newSetFromMap(new IdentityHashMap<ObjectCreationExpr,Boolean>());
        queue.add(new Pending(start,null,List.of()));
        int left = 128;
        while (!queue.isEmpty()) {
            var next = queue.removeFirst();
            Expression e = Nodes.unwrap(next.expr);
            Frame frame = next.frame;
            var loads=next.loads;
            if (!seen.computeIfAbsent(frame,k -> new HashMap<>()).computeIfAbsent(loads,
                    k -> Collections.newSetFromMap(new IdentityHashMap<>())).add(e)) continue;
            if (--left<0 || loads.size()>8 || sites.size()>16 || frame!=null && frame.depth>8) {
                AnalysisRun.limit(start,"Срез мест создания объектов");
                return null;
            }
            if (e instanceof ObjectCreationExpr object && object.getAnonymousClassBody().isEmpty()) {
                if (loads.isEmpty()) { sites.add(object); continue; }
                // Содержимое поля определяется конкретным new, а не только классом.
                // Изменяемые поля без доказанного последнего присваивания остаются неизвестными.
                var load=loads.getFirst();
                var type=classes.resolve(object.getType()).orElse(null);
                if (type==null || classes.find(load.owner).orElse(null)!=type) return null;
                var field=type.getFieldByName(load.field).orElse(null);
                if (field==null || field.isStatic() || !field.isFinal() && !Annotations.has(type,"Value")) return null;
                var initializer=field.getVariables().stream().filter(v -> v.getNameAsString().equals(load.field))
                        .findFirst().flatMap(VariableDeclarator::getInitializer).orElse(null);
                var tail=loads.subList(1,loads.size());
                if (initializer!=null) queue.add(new Pending(initializer,null,tail));
                else {
                    var index=constructors.apply(object).get(load.field);
                    if (index==null) return null;
                    queue.add(new Pending(object.getArgument(index),frame,tail));
                }
            } else if (e instanceof CastExpr cast) {
                queue.add(new Pending(cast.getExpression(),frame,loads));
            } else if (e instanceof ConditionalExpr c) {
                queue.add(new Pending(c.getThenExpr(),frame,loads));
                queue.add(new Pending(c.getElseExpr(),frame,loads));
            } else if (e instanceof MethodCallExpr c) {
                var methods = graph.targetsOf(c);
                if (methods.isEmpty() || methods.size()>6) return null;
                for (var method : methods) {
                    if (method.getBody().isEmpty() || method.getParameters().size()!=c.getArguments().size()
                            || method.getParameters().stream().anyMatch(Parameter::isVarArgs)
                            || TransactionScopes.isAsync(method)) return null;
                    var values = returns.computeIfAbsent(method,m -> m.findAll(ReturnStmt.class).stream()
                            .filter(r -> r.findAncestor(MethodDeclaration.class).orElse(null)==m
                                    && r.findAncestor(LambdaExpr.class).isEmpty())
                            .flatMap(r -> r.getExpression().stream()).toList());
                    if (values.isEmpty() || values.size()>16) return null;
                    Frame child = new Frame(method,c,frame,frame==null ? 1 : frame.depth+1);
                    for (var value : values) queue.add(new Pending(value,child,loads));
                }
            } else if (e instanceof FieldAccessExpr access && !access.getScope().isThisExpr()) {
                var owner=LocalTypes.typeOf(access.getScope()).orElse(null);
                if (owner==null) return null;
                queue.add(next.read(access.getScope(),frame,owner,access.getNameAsString()));
            } else if (e instanceof NameExpr || e instanceof FieldAccessExpr) {
                Node decl = LocalTypes.findDeclaration(e).orElse(null);
                if (decl instanceof VariableDeclarator v && v.getParentNode().orElse(null) instanceof FieldDeclaration f) {
                    if (!f.isFinal()) return null;
                    if (v.getInitializer().isPresent()) queue.add(new Pending(v.getInitializer().get(),null,loads));
                    else if (frame!=null && !f.isStatic() && frame.call.getScope().isPresent()
                            && frame.method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                            && f.getParentNode().orElse(null)==owner)
                        queue.add(next.read(frame.call.getScope().get(),frame.parent,owner.getNameAsString(),v.getNameAsString()));
                    else return null;
                    continue;
                }
                if (!(e instanceof NameExpr name) || e.findAncestor(LambdaExpr.class).isPresent()
                        || e.findAncestor(TryStmt.class).isPresent()) return null;
                var method = e.findAncestor(MethodDeclaration.class).orElse(null);
                if (method==null || method.getBody().isEmpty()) return null;
                var ir = MethodIR.of(method.getBody().get());
                var use = ir.unique(e);
                String variable = name.getNameAsString();
                if (ir.writes(use,variable)) return null;
                var defs = ir.incoming(use,variable);
                if (defs.inputs().isEmpty()) return null;
                for (var def : defs.inputs()) {
                    if (def==ir.entry()) {
                        if (frame==null || frame.method!=method || !(decl instanceof Parameter p)) return null;
                        int index = method.getParameters().indexOf(p);
                        if (index<0 || frame.call.getArguments().stream().anyMatch(a -> a.findFirst(AssignExpr.class).isPresent()))
                            return null;
                        queue.add(new Pending(frame.call.getArgument(index),frame.parent,loads));
                    } else {
                        Expression value = MethodIR.value(def,variable);
                        if (value==null || value.findAncestor(TryStmt.class).isPresent()) return null;
                        queue.add(new Pending(value,frame,loads));
                    }
                }
            } else return null;
        }
        var names = sites.stream().map(o -> o.getType().getNameWithScope()).distinct().toList();
        return names.size()==1 ? sites.iterator().next().getType().getNameAsString() : null;
    }
}
