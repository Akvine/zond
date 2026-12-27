package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.beans.Introspector;
import java.util.List;
import java.util.ArrayList;
import java.util.function.Consumer;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.JpaEntities;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringDataTypes;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

/** Изменение уже загруженного объекта перед синхронизацией с БД. Новый объект с конструктором — другой случай. */
public final class ManagedWrites {
    private static final PerSources<List<Write>> WRITES = new PerSources<>();

    private ManagedWrites() {
    }

    public record Write(ClassOrInterfaceDeclaration entity, VariableDeclarator property,
                        MethodCallExpr load, Node change, Node sync, ManagedState.Outcome state) {
        public FieldDeclaration field() {
            return (FieldDeclaration) property.getParentNode().orElseThrow();
        }

        public void report(Review scan, String detail) {
            if (scan.explainPaths()) {
                List<Violation.Step> steps = new ArrayList<>();
                MethodCallExpr cause = state.cause();
                if (cause != null && Evidence.before(cause, load)) {
                    steps.add(scan.step(cause, "Задан режим загрузки", 0));
                }
                steps.add(scan.step(load, "Сущность загружена", 0));
                if (cause != null && Evidence.between(load, cause, change)) {
                    steps.add(scan.step(cause, "Изменён режим отслеживания сущности", 0));
                }
                steps.add(scan.step(change, "Изменено свойство " + property.getNameAsString(), 0));
                if (cause != null && Evidence.before(change, cause)) {
                    steps.add(scan.step(cause, "Отслеживание изменений отключено", 0));
                }
                steps.add(scan.step(sync, "Синхронизация состояния с базой", 0));
                scan.report(change, detail, List.copyOf(steps));
            } else {
                scan.report(change, detail);
            }
        }
    }

    public static void immutable(Review scan) {
        HibernateMappings mappings = HibernateMappings.of(scan);
        if (mappings.entities().stream().noneMatch(ManagedWrites::hasImmutable)) {
            return;
        }
        each(scan, write -> {
            if (HibernateMappings.hibernate(write.entity(), "Immutable").isPresent()
                    || HibernateMappings.hibernate(write.field(), "Immutable").isPresent()) {
                write.report(scan, "Hibernate пропустит изменение " + write.entity().getNameAsString()
                        + "." + write.property().getNameAsString() + " из-за @Immutable."
                        + " Проверьте, должно ли новое значение сохраняться в БД.");
            }
        });
    }

    private static boolean hasImmutable(ClassOrInterfaceDeclaration entity) {
        return HibernateMappings.hibernate(entity, "Immutable").isPresent()
                || entity.getFields().stream().anyMatch(field -> HibernateMappings.hibernate(field, "Immutable").isPresent());
    }

    public static void each(Review scan, Consumer<Write> consumer) {
        writes(scan).stream().filter(write -> write.state().tracking() == ManagedState.Tracking.MANAGED)
                .forEach(consumer);
    }

    public static void readOnly(Review scan) {
        if (scan.calls("setReadOnly", "setDefaultReadOnly").findAny().isEmpty()) {
            return;
        }
        writes(scan).stream().filter(write -> write.state().tracking() == ManagedState.Tracking.READ_ONLY)
                .filter(ManagedWrites::mutable)
                .forEach(write -> write.report(scan, "Hibernate не отслеживает изменение "
                        + write.entity().getNameAsString() + "." + write.property().getNameAsString()
                        + " из-за " + write.state().cause().getNameAsString() + "(). "
                        + "Верните объект в режим записи до изменения и проверьте состояние после flush()."));
    }

    public static void detached(Review scan) {
        if (scan.calls("detach", "evict", "clear").findAny().isEmpty()) {
            return;
        }
        writes(scan).stream().filter(write -> write.state().tracking() == ManagedState.Tracking.DETACHED)
                .filter(write -> write.sync() instanceof MethodCallExpr call && call.getNameAsString().equals("flush"))
                .filter(ManagedWrites::mutable)
                .forEach(write -> write.report(scan, "После " + write.state().cause().getNameAsString()
                        + "() экземпляр " + write.entity().getNameAsString() + " отсоединён. "
                        + "Последующий flush() сам по себе не запишет изменение "
                        + write.property().getNameAsString() + ". Проверьте, как оно сохраняется."));
    }

    public static boolean mutable(Write write) {
        return HibernateMappings.hibernate(write.entity(), "Immutable").isEmpty()
                && HibernateMappings.hibernate(write.field(), "Immutable").isEmpty()
                && HibernateMappings.jpa(write.field(), "Column")
                        .filter(column -> HibernateMappings.flag(column, "updatable", false)).isEmpty();
    }

    private static List<Write> writes(Review scan) {
        return WRITES.get(scan.context().sources(), ignored -> collect(scan));
    }

    private static List<Write> collect(Review scan) {
        HibernateMappings mappings = HibernateMappings.of(scan);
        List<Write> writes = new ArrayList<>();
        scan.calls("find", "get", "getReference", "load", "findById", "getReferenceById").forEach(call -> {
            boolean repository = call.getNameAsString().endsWith("ById");
            if (!repository && !OrmCalls.readsKey(call)) {
                return;
            }
            Node source = repository ? call.getScope().filter(SpringDataTypes::receiver)
                    .flatMap(LocalTypes::findDeclaration).orElse(null) : OrmCalls.session(call);
            if (source == null) {
                return;
            }
            ClassOrInterfaceDeclaration entity = repository
                    ? RepositoryEntities.entityOf(call.getScope().orElseThrow(), mappings.classes()).orElse(null)
                    : OrmCalls.target(call, mappings).orElse(null);
            if (entity == null || HibernateMappings.jpa(entity, "Entity").isEmpty()) {
                return;
            }
            MethodDeclaration method = call.findAncestor(MethodDeclaration.class).orElse(null);
            VariableDeclarator variable = local(call);
            if (method == null || variable == null || Nodes.isInNestedScope(call, method)
                    || ConstantValues.isReassigned(variable)) {
                return;
            }
            List<MethodCallExpr> calls = method.findAll(MethodCallExpr.class).stream()
                    .filter(event -> !Nodes.isInNestedScope(event, method)).toList();
            Load context = new Load(method, source, variable, call, entity, calls);
            for (AssignExpr assign : method.findAll(AssignExpr.class)) {
                if (assign.getTarget() instanceof FieldAccessExpr field
                        && LocalTypes.aliasRoot(field.getScope()).orElse(null) == variable) {
                    context.accept(writes, field.getNameAsString(), assign);
                }
            }
            for (MethodCallExpr setter : calls) {
                String name = setter.getNameAsString();
                if (name.length() > 3 && name.startsWith("set") && setter.getArguments().size() == 1
                        && setter.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == variable) {
                    context.accept(writes, Introspector.decapitalize(name.substring(3)), setter);
                }
            }
        });
        return List.copyOf(writes);
    }

    private static VariableDeclarator local(MethodCallExpr load) {
        Expression result = load;
        if (load.getNameAsString().equals("findById")) {
            if (!(load.getParentNode().orElse(null) instanceof MethodCallExpr unwrap) || unwrap.getScope().orElse(null) != load
                    || !(unwrap.getNameAsString().equals("get") || unwrap.getNameAsString().equals("orElseThrow"))) {
                return null;
            }
            result = unwrap;
        }
        return result.getParentNode().orElse(null) instanceof VariableDeclarator variable ? variable : null;
    }

    public record Load(MethodDeclaration method, Node source, VariableDeclarator variable, MethodCallExpr call,
                       ClassOrInterfaceDeclaration entity, List<MethodCallExpr> calls) {
        private Node synchronization(Node change) {
            for (MethodCallExpr event : calls) {
                if (!Evidence.before(change, event)) {
                    continue;
                }
                String operation = event.getNameAsString();
                if (operation.equals("flush") && OrmCalls.session(event) == source) {
                    return event;
                }
                if (event.getArguments().size() != 1
                        || LocalTypes.aliasRoot(event.getArgument(0)).orElse(null) != variable) {
                    continue;
                }
                if ((operation.equals("save") || operation.equals("saveAndFlush"))
                        && event.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == source) {
                    return event;
                }
                if (operation.equals("merge") || operation.equals("save") || operation.equals("update")
                        || operation.equals("saveAndFlush") || operation.equals("saveOrUpdate")) {
                    return null;
                }
            }
            return TransactionalAnnotations.transactionOf(method)
                    .filter(annotation -> !TransactionalAnnotations.excludesTransaction(annotation)
                            && !TransactionalAnnotations.supportsOnly(annotation)
                            && !TransactionalAnnotations.isReadOnly(annotation)).isPresent() ? method : null;
        }

        private void accept(List<Write> writes, String name, Node change) {
            if (!Evidence.before(call, change) || Nodes.isInNestedScope(change, method)
                    || ConstantValues.isUnreachable(change, method)) {
                return;
            }
            VariableDeclarator property = DeclaredMembers.of(entity).field(name).orElse(null);
            if (property == null || !(property.getParentNode().orElse(null) instanceof FieldDeclaration field)
                    || field.isStatic() || field.isTransient() || HibernateMappings.jpa(field, "Transient").isPresent()
                    || Annotations.hasAny(field, JpaEntities.RELATION_ANNOTATIONS)) {
                return;
            }
            Node sync = synchronization(change);
            if (sync != null) {
                ManagedState.Outcome state = ManagedState.until(call, change, sync, source, calls);
                if (state.tracking() != ManagedState.Tracking.UNKNOWN) {
                    writes.add(new Write(entity, property, call, change, sync, state));
                }
            }
        }
    }
}
