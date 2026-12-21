package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.types.ResolvedType;
import ru.akvine.zond.rules.flow.JmixCallbackContracts.ControllerUses;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

/** При удалении Jmix передаёт исходные атрибуты загруженной записи. При обновлении — только изменённые. */
public final class JmixEntityChanges {
    private static final String EVENT = "io.jmix.core.event.EntityChangedEvent";
    private static final String LISTENER = "org.springframework.context.event.EventListener";

    private JmixEntityChanges() {
    }

    public static boolean hasRequiredOriginal(MethodCallExpr getter) {
        if (!(getter.getScope().orElse(null) instanceof MethodCallExpr changes)
                || !changes.getNameAsString().equals("getChanges") || !changes.getArguments().isEmpty()
                || !(changes.getScope().orElse(null) instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter parameter)) {
            return false;
        }
        try {
            String attribute = JmixComponentContracts.argument(getter);
            return !attribute.isBlank() && !attribute.contains(".")
                    && Types.bytecodeMethod(getter).filter(method -> method.declaringType().getQualifiedName()
                            .equals("io.jmix.core.event.AttributeChanges")).isPresent()
                    && deletesOnly(getter, parameter, true)
                    && LibraryTypes.argument(parameter.getType(), 0)
                            .filter(type -> required(type, attribute)).isPresent();
        } catch (RuntimeException | StackOverflowError unresolved) {
            return false;
        }
    }

    private static boolean required(Type entity, String attribute) {
        ResolvedType resolved = Types.resolve(entity).orElse(null);
        if (resolved == null || !resolved.isReferenceType()) {
            return false;
        }
        TypeDeclaration<?> declaration = Types.projectType(resolved).orElse(null);
        if (declaration == null) {
            CompilationUnit unit = entity.findCompilationUnit().orElseThrow();
            return unit.containsData(BytecodeContracts.KEY) && unit.getData(BytecodeContracts.KEY)
                    .requiredStringAttribute(resolved.asReferenceType().getQualifiedName(), attribute);
        }
        FieldDeclaration field = declaration.getFieldByName(attribute).orElse(null);
        if (field == null || field.isStatic()) {
            return false;
        }
        AnnotationExpr column = Annotations.find(field, "Column").orElse(null);
        return column != null && column.isNormalAnnotationExpr()
                && (LibraryTypes.imported(column, "javax.persistence.Column", "Column")
                        || LibraryTypes.imported(column, "jakarta.persistence.Column", "Column"))
                && column.asNormalAnnotationExpr().getPairs().stream().anyMatch(pair ->
                        pair.getNameAsString().equals("nullable") && pair.getValue().isBooleanLiteralExpr()
                                && !pair.getValue().asBooleanLiteralExpr().getValue());
    }

    private static boolean deletesOnly(MethodCallExpr site, Parameter event, boolean followCaller) {
        if (!(event.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || !LibraryTypes.isType(event.getType(), EVENT)
                || method.findFirst(AssignExpr.class, assignment ->
                        LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == event).isPresent()
                || Nodes.isInNestedScope(site, method)) {
            return false;
        }
        ControllerUses uses = ControllerUses.of(method);
        if (Annotations.has(method, "EventListener") && LibraryTypes.imported(method, LISTENER, "EventListener")
                && uses.noDirectCalls(method)) {
            return guarded(site, event, method);
        }
        if (!followCaller || !method.isPrivate() || !method.getAnnotations().isEmpty()) {
            return false;
        }
        int index = method.getParameters().indexOf(event);
        return uses.allCallers(method, call -> LocalTypes.findDeclaration(call.getArgument(index)).orElse(null)
                instanceof Parameter original && deletesOnly(call, original, false));
    }

    private static boolean guarded(MethodCallExpr site, Parameter event, MethodDeclaration method) {
        Node child = site;
        while (child != method) {
            Node parent = child.getParentNode().orElseThrow();
            if (parent instanceof IfStmt branch && child != branch.getCondition()
                    && Guards.implies(branch.getCondition(), child == branch.getThenStmt(),
                            (test, truth) -> comparesDeletion(test, truth, event))) {
                return true;
            }
            if (parent instanceof SwitchEntry entry && entry.getParentNode().orElse(null) instanceof SwitchStmt choice
                    && readsKind(choice.getSelector(), event) && entry.getLabels().size() == 1
                    && entry.getLabels().get(0) instanceof NameExpr label
                    && label.getNameAsString().equals("DELETED") && noFallThrough(choice, entry)) {
                return true;
            }
            child = parent;
        }
        return false;
    }

    private static boolean noFallThrough(SwitchStmt choice, SwitchEntry entry) {
        if (entry.getType() != SwitchEntry.Type.STATEMENT_GROUP) {
            return true;
        }
        int index = choice.getEntries().indexOf(entry);
        if (index == 0) {
            return true;
        }
        SwitchEntry previous = choice.getEntry(index - 1);
        if (previous.getStatements().isEmpty()) {
            return false;
        }
        Statement end = previous.getStatements().getLast().orElseThrow();
        return end.isBreakStmt() || end.isReturnStmt() || end.isThrowStmt();
    }

    private static boolean comparesDeletion(Expression test, boolean truth, Parameter event) {
        if (test instanceof BinaryExpr binary && (truth ? binary.getOperator() == BinaryExpr.Operator.EQUALS
                : binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            return pair(binary.getLeft(), binary.getRight(), event);
        }
        return truth && test instanceof MethodCallExpr equals && equals.getNameAsString().equals("equals")
                && equals.getArguments().size() == 1 && equals.getScope().isPresent()
                && pair(equals.getScope().get(), equals.getArgument(0), event);
    }

    private static boolean pair(Expression first, Expression second, Parameter event) {
        return readsKind(first, event) && deletion(second) || readsKind(second, event) && deletion(first);
    }

    private static boolean deletion(Expression value) {
        return value instanceof FieldAccessExpr constant && constant.getNameAsString().equals("DELETED")
                && Types.resolve(value).filter(type -> type.isReferenceType()
                        && type.asReferenceType().getQualifiedName().replace('$', '.').equals(EVENT + ".Type")).isPresent();
    }

    private static boolean readsKind(Expression value, Parameter event) {
        return value instanceof MethodCallExpr call && call.getNameAsString().equals("getType")
                && call.getArguments().isEmpty()
                && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == event;
    }
}
