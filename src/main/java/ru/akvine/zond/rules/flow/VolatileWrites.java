package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Записи в одно поле после создания объекта. Хранится на объявлении только до конца анализа проекта. */
public record VolatileWrites(boolean resets, boolean onlyNonNull, boolean underMonitor) {
    private static final VolatileWrites UNKNOWN = new VolatileWrites(false, false, false);
    private static final DataKey<VolatileWrites> KEY = new DataKey<>() {};
    private static final Set<String> GENERATED = Set.of("Data", "Setter", "Entity", "ConfigurationProperties");
    private static final Set<String> INJECTED = Set.of("Setter", "Autowired", "Inject", "Value", "Resource");

    public static VolatileWrites of(VolatileRead read) {
        FieldDeclaration field = read.field();
        if (!(field.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
            return UNKNOWN;
        }
        VariableDeclarator member = DeclaredMembers.of(owner).field(read.name()).orElse(null);
        if (member == null) {
            return UNKNOWN;
        }
        synchronized (member) {
            if (!member.containsData(KEY)) {
                member.setData(KEY, analyze(owner, field, member));
            }
            return member.getData(KEY);
        }
    }

    public static VolatileWrites analyze(TypeDeclaration<?> owner, FieldDeclaration field, VariableDeclarator member) {
        boolean closed = field.isPrivate() && !field.isStatic() && !Annotations.hasAny(owner, GENERATED)
                && !Annotations.hasAny(field, INJECTED);
        boolean guarded = true;
        boolean nonNull = true;
        boolean reset = false;
        int writes = 0;
        Node unit = owner.findCompilationUnit().map(Node.class::cast).orElse(owner);
        for (AssignExpr write : unit.findAll(AssignExpr.class)) {
            Expression target = Nodes.unwrap(write.getTarget());
            if (target instanceof FieldAccessExpr access && access.getNameAsString().equals(member.getNameAsString())
                    && !access.getScope().isThisExpr()) {
                // Запись через другой объект, в том числе из внешнего класса. Владельца не подменяем по имени.
                closed = false;
                continue;
            }
            if (LocalTypes.findDeclaration(target).orElse(null) != member) {
                continue;
            }
            Node scope = Nodes.enclosingCallable(write).orElse(null);
            if (scope instanceof ConstructorDeclaration && !Nodes.isInNestedScope(write, scope)) {
                continue;
            }
            writes++;
            Expression value = Nodes.unwrap(write.getValue());
            reset |= value.isNullLiteralExpr();
            nonNull &= write.getOperator() == AssignExpr.Operator.ASSIGN && nonNullValue(value);
            guarded &= scope instanceof MethodDeclaration writer && writer.getParentNode().orElse(null) == owner
                    && !writer.isStatic() && !Nodes.isInNestedScope(write, writer)
                    && (writer.isSynchronized() || write.findAncestor(SynchronizedStmt.class)
                    .filter(lock -> Nodes.unwrap(lock.getExpression()).isThisExpr()).isPresent());
        }
        return new VolatileWrites(reset, closed && writes > 0 && nonNull, closed && writes > 0 && guarded);
    }

    public static boolean nonNullValue(Expression value) {
        return value.isObjectCreationExpr() || value.isArrayCreationExpr() || value.isLiteralExpr() && !value.isNullLiteralExpr()
                || value instanceof MethodCallExpr call && call.getNameAsString().equals("requireNonNull")
                && LibrarySymbols.qualified(call, "java.util.Objects");
    }

    public static boolean protectedRead(Expression value, Node check, FlowState state) {
        Expression read = LocalTypes.initialExpression(value);
        if (check == null || !Evidence.before(check, read)) {
            return false;
        }
        Node scope = Nodes.enclosingCallable(read).orElse(null);
        if (scope == null || Nodes.enclosingCallable(check).orElse(null) != scope || Nodes.isInNestedScope(read, scope)) {
            return false;
        }
        Expression receiver = read instanceof MethodCallExpr call ? call.getScope().map(Nodes::unwrap).orElse(null)
                : read instanceof FieldAccessExpr access ? Nodes.unwrap(access.getScope()) : null;
        if (!sameMonitor(scope, check, read, receiver)) {
            return false;
        }
        VolatileRead source = VolatileRead.of(read, state);
        if (source == null || !of(source).underMonitor()) {
            return false;
        }
        // Вызов внутри секции может сбросить значение повторным входом либо отпустить монитор через wait().
        return scope.findFirst(MethodCallExpr.class, call -> Evidence.between(check, call, read)).isEmpty();
    }

    public static boolean sameMonitor(Node scope, Node check, Expression read, Expression receiver) {
        boolean current = receiver == null || receiver.isThisExpr();
        if (current && scope instanceof MethodDeclaration method && method.isSynchronized() && !method.isStatic()) {
            return true;
        }
        SynchronizedStmt lock = check.findAncestor(SynchronizedStmt.class).orElse(null);
        if (lock == null || !Nodes.isInside(read, lock.getBody()) || !Nodes.isInside(check, lock.getBody())) {
            return false;
        }
        Expression monitor = Nodes.unwrap(lock.getExpression());
        if (current) {
            return monitor.isThisExpr();
        }
        Node declaration = LocalTypes.aliasRoot(receiver).orElse(null);
        return declaration != null && LocalTypes.aliasRoot(monitor).orElse(null) == declaration
                && InclusiveArrayBound.stable(declaration);
    }
}
