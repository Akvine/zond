package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.NonEmptyLists;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class ListGetFirstWithoutCheckRule extends AbstractRule {
    private static final String GET = "get";
    private static final String FIRST_INDEX = "0";
    private static final Set<String> CAUGHT = Set.of(
            "IndexOutOfBoundsException", "ArrayIndexOutOfBoundsException", "RuntimeException", "Exception",
            "Throwable");
    private static final Set<String> LIST_TYPES = Set.of("List", "ArrayList", "LinkedList");

    // Методы, которые заведомо возвращают список: stream.toList().get(0), repository.findAll().get(0)
    private static final Set<String> LIST_SOURCES = Set.of("toList", "findAll");

    // Массивы, в которых первый элемент есть по самому устройству вызова: части строки после split (их длину
    // проверяет jr:223), параметры типа и конструкторы при отражении, аргументы перехваченного вызова, цепочка
    // сертификатов. Пустым бывает массив данных - ответ другой системы, записи, файлы каталога
    private static final Set<String> SURE_ELEMENTS = Set.of(
            "String", "Object", "Class", "Type", "TypeVariable", "Method", "Field", "Constructor", "Parameter",
            "Annotation", "StackTraceElement", "Certificate", "X509Certificate",
            "byte", "char", "short", "int", "long", "float", "double", "boolean");
    private static final Set<String> SURE_SOURCES =
            Set.of("split", "values", "toArray", "getEnumConstants", "divideAndRemainder");

    @Override
    public String code() {
        return RuleCodes.LIST_GET_FIRST_WITHOUT_CHECK_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет list.get(0) и первый элемент массива из вызова без проверки на пустоту";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>(sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> GET.equals(call.getNameAsString()) && call.getArguments().size() == 1)
                .filter(call -> call.getArgument(0).isIntegerLiteralExpr()
                        && FIRST_INDEX.equals(call.getArgument(0).asIntegerLiteralExpr().getValue()))
                .filter(call -> call.getScope().filter(scope -> isUncheckedList(scope, call)).isPresent())
                // В тестах размер списка проверяют утверждением (hasSize, assertEquals), а не условием
                .filter(call -> !TestClasses.isFixture(sourceFile, call))
                // try { value = list.get(0); } catch (IndexOutOfBoundsException e) { ... }: пустой список уже учтен
                .filter(call -> !CodeContexts.isCaught(call, CAUGHT))
                .map(call -> listViolation(sourceFile, call))
                .toList());
        sourceFile.nodesOf(ArrayAccessExpr.class).stream()
                .filter(this::isFirstIndex)
                .filter(this::isUncheckedCallResult)
                .filter(access -> !TestClasses.isFixture(sourceFile, access) && !CodeContexts.isCaught(access, CAUGHT))
                .map(access -> violation(sourceFile, access,
                        "'" + access + "' без проверки длины массива: если вызов вернет пустой массив, будет"
                                + " ArrayIndexOutOfBoundsException; проверьте length"))
                .forEach(violations::add);
        violations.sort(Comparator.comparingInt(Violation::line));
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    /**
     * {@code Report[] reports = client.load(id); reports[0]}: локальный массив данных, которому присваивают только
     * результаты вызовов, а длину перед обращением не проверяют
     */
    private boolean isUncheckedCallResult(ArrayAccessExpr access) {
        Expression array = Nodes.unwrap(access.getName());
        if (!array.isNameExpr()) {
            return false;
        }
        Optional<VariableDeclarator> variable = LocalTypes.findDeclaration(array)
                .filter(declaration -> declaration instanceof VariableDeclarator)
                .map(declaration -> (VariableDeclarator) declaration)
                .filter(declaration -> declaration.getParentNode()
                        .filter(parent -> parent instanceof FieldDeclaration)
                        .isEmpty());
        if (variable.isEmpty() || !isDataArray(variable.get())) {
            return false;
        }
        String name = array.asNameExpr().getNameAsString();
        // matrix[0][1] = 0 рядом с matrix[i][i]: с массивом работают по местам - его размер задан при создании
        boolean positional = Nodes.enclosingCallable(access).stream()
                .flatMap(callable -> callable.findAll(ArrayAccessExpr.class).stream())
                .filter(other -> Nodes.unwrap(other.getName()).toString().equals(name))
                .anyMatch(other -> !isFirstIndex(other) || isWritten(other));
        if (positional) {
            return false;
        }
        List<Expression> values = new ArrayList<>();
        variable.get().getInitializer().ifPresent(values::add);
        Nodes.enclosingCallable(access).stream()
                .flatMap(callable -> callable.findAll(AssignExpr.class).stream())
                .filter(assignment -> assignment.getTarget().toString().equals(name))
                .map(AssignExpr::getValue)
                .forEach(values::add);
        return !values.isEmpty() && values.stream().map(Nodes::unwrap).allMatch(this::isDataCall)
                && !FirstElementGuard.proven(array, access, true);
    }

    private boolean isFirstIndex(ArrayAccessExpr access) {
        return access.getIndex().isIntegerLiteralExpr()
                && FIRST_INDEX.equals(access.getIndex().asIntegerLiteralExpr().getValue());
    }

    // holder[0] = value: в массив пишут, а не читают из него чужой результат
    private boolean isWritten(ArrayAccessExpr access) {
        return access.getParentNode()
                .filter(parent -> parent instanceof AssignExpr assignment && assignment.getTarget() == access)
                .isPresent();
    }

    // Массив массивов - матрица, которую создают с заданным размером
    private boolean isDataArray(VariableDeclarator variable) {
        if (!variable.getType().isArrayType()) {
            return false;
        }
        Type element = variable.getType().asArrayType().getComponentType();
        return !element.isArrayType() && !SURE_ELEMENTS.contains(LocalTypes.typeName(element));
    }

    private boolean isDataCall(Expression value) {
        return value.isMethodCallExpr() && !SURE_SOURCES.contains(value.asMethodCallExpr().getNameAsString());
    }

    private Violation listViolation(SourceFile sourceFile, MethodCallExpr call) {
        ListReadPair pair = ListReadPair.containing(call);
        if (pair != null) {
            return violation(sourceFile, pair.first(), pair.explanation());
        }
        return violation(sourceFile, call, "'" + call + "' без проверки на пустоту. На пустом списке будет "
                + "IndexOutOfBoundsException. Проверьте isEmpty() либо используйте stream().findFirst().");
    }

    private boolean isUncheckedList(Expression scope, MethodCallExpr call) {
        Expression value = Nodes.unwrap(scope);
        if (value.isMethodCallExpr()) {
            return LIST_SOURCES.contains(value.asMethodCallExpr().getNameAsString());
        }
        Optional<String> type = LocalTypes.typeOf(value);
        if (type.isEmpty() && value instanceof FieldAccessExpr field) {
            type = ListIdentity.memberType(field);
        }
        return type.filter(LIST_TYPES::contains).isPresent() && !FirstElementGuard.proven(value, call, false)
                && !isFilledConstant(value) && !NonEmptyGroups.proven(value, call)
                && !NonEmptyLists.proven(value, call);
    }

    public static boolean fixedList(Expression expression) {
        Expression initial = Nodes.unwrap(expression);
        if (!(initial instanceof MethodCallExpr call)
                || !NonEmptyLists.fixedSizeArguments(call)) {
            return false;
        }
        // Неполные фрагменты без импортов List и Arrays остаются понятными.
        return switch (call.getNameAsString()) {
            case "asList" -> LibrarySymbols.on(call, "java.util.Arrays");
            case "of" -> LibrarySymbols.on(call, "java.util.List");
            default -> false;
        };
    }

    private boolean isFilledConstant(Expression list) {
        return LocalTypes.findDeclaration(list)
                .filter(VariableDeclarator.class::isInstance)
                .map(VariableDeclarator.class::cast)
                .filter(variable -> variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                        ? field.isStatic() && field.isFinal() : !ConstantValues.isReassigned(variable))
                .flatMap(VariableDeclarator::getInitializer).filter(ListGetFirstWithoutCheckRule::fixedList).isPresent();
    }
}
