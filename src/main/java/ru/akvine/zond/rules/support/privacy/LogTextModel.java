package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LoggedText;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.privacy.RenderProjection.Field;
import ru.akvine.zond.rules.support.privacy.RenderProjection.TextContract;

import java.util.List;
import java.util.Set;

/** Доказательство, что ни один фрагмент, выводимый из объекта запроса, не несёт переводы строк клиента. */
public final class LogTextModel {
    private static final int MAX_DEPTH = 10;
    private static final Set<String> DYNAMIC = Set.of("JsonTypeInfo", "JsonSubTypes", "JsonDeserialize");
    private final ProjectClasses classes;
    private int remaining = 128;

    public LogTextModel(ProjectClasses classes) {
        this.classes = classes;
    }

    public boolean singleLine(Expression expression, int depth) {
        return singleLine(expression, depth, CheckedLogBody.NONE);
    }

    public boolean singleLine(Expression expression, int depth, CheckedLogBody context) {
        if (depth >= MAX_DEPTH || remaining-- <= 0) {
            return false;
        }
        Expression value = LocalTypes.initialExpression(expression);
        if (value.isLiteralExpr()) {
            return true;
        }
        if (value instanceof BinaryExpr plus && plus.getOperator() == BinaryExpr.Operator.PLUS) {
            return singleLine(plus.getLeft(), depth + 1, context) && singleLine(plus.getRight(), depth + 1, context);
        }
        if (value instanceof ConditionalExpr choice) {
            return singleLine(choice.getThenExpr(), depth + 1, context) && singleLine(choice.getElseExpr(), depth + 1, context);
        }
        if (value instanceof FieldAccessExpr field && fixedField(field)) {
            return true;
        }
        LogValueType type = LogValueType.of(value, 0);
        // Локальная String хранит снимок на момент вызова геттера. Ссылка на DTO остаётся живой до вывода.
        Expression observed = value != expression && type.type() != null
                && LibraryTypes.compatible(type.type(), "java.lang.String") ? value : expression;
        CheckedLogBody checked = CheckedLogBody.read(expression, observed, context, classes, 0);
        if (checked.constrained()) {
            return true;
        }
        if (value instanceof MethodCallExpr call && fixedResult(call, depth, context)) {
            return true;
        }
        return safe(type, depth, false, checked);
    }

    public boolean fixedField(FieldAccessExpr field) {
        TypeDeclaration<?> owner = LogValueType.of(field.getScope(), 0).declaration();
        if (owner == null) {
            return false;
        }
        VariableDeclarator member = DeclaredMembers.of(owner).field(field.getNameAsString()).orElse(null);
        return member != null && member.getParentNode().orElse(null) instanceof FieldDeclaration declaration
                && (declaration.isStatic() || declaration.isFinal() && member.getInitializer()
                .flatMap(ConstantValues::evaluate).isPresent());
    }

    public boolean fixedResult(MethodCallExpr call, int depth, CheckedLogBody context) {
        String name = call.getNameAsString();
        if (call.getArguments().size() == 1) {
            if (name.equals("valueOf") && LibrarySymbols.on(call, "java.lang.String")
                    || name.equals("toString") && LibrarySymbols.on(call, "java.util.Objects")) {
                return singleLine(call.getArgument(0), depth + 1, context);
            }
            if (name.equals("toString") && (LibrarySymbols.on(call, "java.lang.Integer")
                    || LibrarySymbols.on(call, "java.lang.Long"))) {
                return true;
            }
        }
        if (!call.getArguments().isEmpty()) {
            return LoggedText.replacement(call) && LoggedText.singleLine(call);
        }
        Expression receiver = call.getScope().orElse(null);
        if (receiver == null) {
            return false;
        }
        if (name.equals("toString")) {
            return singleLine(receiver, depth + 1, context);
        }
        if (name.equals("length") && LoggedText.string(receiver)) {
            return true;
        }
        LogValueType type = LogValueType.of(receiver, 0);
        MethodDeclaration method = type.method(name);
        return method != null && closed(type.declaration()) && returnsSingleLine(method, depth, CheckedLogBody.NONE);
    }

    public boolean returnsSingleLine(MethodDeclaration method, int depth, CheckedLogBody context) {
        List<Expression> results = DiagnosticMethods.returns(method);
        if (results.isEmpty()) {
            return false;
        }
        for (Expression result : results) {
            if (!singleLine(result, depth + 1, context)) {
                return false;
            }
        }
        return true;
    }

    public boolean closed(TypeDeclaration<?> owner) {
        if (owner instanceof RecordDeclaration) {
            return true;
        }
        return owner instanceof ClassOrInterfaceDeclaration type && !type.isInterface() && !type.isAbstract()
                && !Annotations.hasAny(type, DYNAMIC) && (type.isFinal() || classes.hierarchy().children(type).isEmpty());
    }

    public boolean safe(LogValueType value, int depth, boolean parent, CheckedLogBody checked) {
        Type type = value.type();
        if (type == null || depth >= MAX_DEPTH || remaining-- <= 0) {
            return false;
        }
        if (LogScalars.safe(type)) {
            return true;
        }
        if (type.isArrayType()) {
            return safe(value.resolve(type.asArrayType().getComponentType()), depth + 1, false, CheckedLogBody.NONE);
        }
        if (!(type instanceof ClassOrInterfaceType named)) {
            return false;
        }
        RenderShape.Kind kind = RenderShapes.writtenContainer(named);
        if (kind == RenderShape.Kind.MAP) {
            return safe(value.argument(0), depth + 1, false, CheckedLogBody.NONE) && safe(value.argument(1), depth + 1, false, CheckedLogBody.NONE);
        }
        if (kind == RenderShape.Kind.OPTIONAL || kind == RenderShape.Kind.ELEMENTS) {
            return safe(value.argument(0), depth + 1, false, CheckedLogBody.NONE);
        }
        TypeDeclaration<?> owner = value.declaration();
        if (owner == null || !parent && !closed(owner)) {
            return false;
        }
        TextContract contract = TextContract.of(owner);
        for (MethodDeclaration method : contract.methods()) {
            if (!returnsSingleLine(method, depth, checked)) {
                return false;
            }
        }
        for (Field field : RenderProjection.collectFields(owner, DiagnosticFlow.RenderFormat.TEXT)) {
            if (!contract.contains(field)) {
                continue;
            }
            MethodDeclaration getter = contract.useGetters() ? RenderProjection.getter(owner, field).orElse(null) : null;
            CheckedLogBody property = checked.property(field.member().name(), getter == null ? null : getter.getNameAsString());
            boolean safe = property.constrained() || (getter != null ? returnsSingleLine(getter, depth, checked)
                    : safe(value.member(field.type()), depth + 1, false, property));
            if (!safe) {
                return false;
            }
        }
        if (owner instanceof ClassOrInterfaceDeclaration declaration && !declaration.getExtendedTypes().isEmpty()
                && (contract.generated() ? contract.callSuper() : contract.methods().isEmpty())) {
            return safe(value.parent(), depth + 1, true, CheckedLogBody.NONE);
        }
        return true;
    }
}
