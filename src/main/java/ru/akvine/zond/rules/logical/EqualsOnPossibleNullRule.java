package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class EqualsOnPossibleNullRule extends AbstractRule implements ProjectRule {
    private static final String ENTRY_KEY = "getKey";
    private static final Set<String> EQUALS_METHODS = Set.of("equals", "equalsIgnoreCase");
    private static final Pattern GETTER = Pattern.compile("^get[A-Z].*");
    private static final Set<String> NAME_GETTERS = Set.of("getName", "getSimpleName", "getTypeName");
    private static final Set<String> NAMED_TYPES = Set.of(
            "Method", "Field", "Class", "Constructor", "Executable", "Member", "Thread", "File", "Package");

    @Override
    public String code() {
        return RuleCodes.EQUALS_ON_POSSIBLE_NULL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет equals со строкой-литералом у значения, которое может быть null";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> files) {
        StringPropertyWrites writes = new StringPropertyWrites(files);
        return files.stream().flatMap(source -> source.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> EQUALS_METHODS.contains(call.getNameAsString()) && call.getArguments().size() == 1)
                .filter(call -> call.getArgument(0).isStringLiteralExpr() && call.getScope().isPresent())
                .filter(call -> mayBeNull(call.getScope().get()) && !TestClasses.isInside(call))
                .filter(call -> !isNullChecked(call) && !isDereferencedEarlier(call))
                .filter(call -> !knownValue(Nodes.unwrap(call.getScope().get()), writes))
                .map(call -> finding(source, call, writes))).toList();
    }

    private boolean knownValue(Expression receiver, StringPropertyWrites writes) {
        if (receiver instanceof NameExpr name
                && LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter parameter
                && parameter.getParentNode().orElse(null) instanceof MethodDeclaration method && method.isPrivate()) {
            return writes.supplied(name);
        }
        return receiver instanceof MethodCallExpr getter && FrameworkStringValues.required(getter);
    }

    private Violation finding(SourceFile source, MethodCallExpr call, StringPropertyWrites writes) {
        Expression receiver = Nodes.unwrap(call.getScope().orElseThrow());
        String preferred = call.getArgument(0) + "." + call.getNameAsString() + "(" + receiver + ")";
        if (receiver instanceof MethodCallExpr getter && writes.initialized(getter)) {
            return violation(source, call, "В найденных конструкторах и сеттерах для '" + receiver
                    + "' передаются строки. Проверьте возможность null при внешнем создании объекта."
                    + " Устойчивое к null сравнение — " + preferred).withConfidence(Confidence.SUSPICION);
        }
        return violation(source, call, "Если '" + receiver + "' окажется null, сравнение вызовет"
                + " NullPointerException. Для обработки null как несовпадения используйте " + preferred);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // Значение пришло извне: параметр метода либо свойство другого объекта (order.getStatus()).
    // toString(), trim() и подобные null не возвращают; локальная переменная и поле - на совести автора
    private boolean mayBeNull(Expression scope) {
        Expression value = Nodes.unwrap(scope);
        if (value.isMethodCallExpr()) {
            if (nullableLookup(value.asMethodCallExpr())) {
                return true;
            }
            return GETTER.matcher(value.asMethodCallExpr().getNameAsString()).matches()
                    && value.asMethodCallExpr().getArguments().isEmpty()
                    // entry.getKey(): пустых ключей в картах на практике не держат
                    && !ENTRY_KEY.equals(value.asMethodCallExpr().getNameAsString())
                    && !isAlwaysNamed(value.asMethodCallExpr());
        }
        return value.isNameExpr() && LocalTypes.findDeclaration(value)
                .filter(declaration -> declaration instanceof Parameter)
                .isPresent();
    }

    public boolean nullableLookup(MethodCallExpr call) {
        if (call.getArguments().size() != 1) {
            return false;
        }
        if ("getenv".equals(call.getNameAsString())) {
            return MethodCalls.isStaticCallOn(call, "java.lang.System");
        }
        return "getProperty".equals(call.getNameAsString())
                && (MethodCalls.isStaticCallOn(call, "java.lang.System")
                || call.getScope().filter(scope -> LibraryTypes.isType(scope, "java.util.Properties")).isPresent())
                && !immediatelyAssigned(call);
    }

    // Считаем только соседние операторы. Другой вызов между записью и чтением мог удалить свойство.
    public boolean immediatelyAssigned(MethodCallExpr lookup) {
        if (!lookup.getArgument(0).isStringLiteralExpr()
                || !(lookup.getParentNode().orElse(null) instanceof MethodCallExpr equality)
                || !(equality.getParentNode().orElse(null) instanceof Statement current)
                || !(current.getParentNode().orElse(null) instanceof BlockStmt block)
                || !(current instanceof ReturnStmt || current instanceof IfStmt branch && branch.getCondition() == equality)) {
            return false;
        }
        Statement previous = null;
        for (Statement statement : block.getStatements()) {
            if (statement == current) {
                break;
            }
            previous = statement;
        }
        return previous instanceof ExpressionStmt assignment
                && assignment.getExpression() instanceof MethodCallExpr setter
                && setter.getNameAsString().equals("setProperty") && setter.getArguments().size() == 2
                && lookup.getScope().equals(setter.getScope())
                && lookup.getArgument(0).equals(setter.getArgument(0)) && setter.getArgument(1).isStringLiteralExpr();
    }

    // method.getName(), type.getSimpleName(), file.getName(): имя у метода, класса, потока и файла есть всегда
    private boolean isAlwaysNamed(MethodCallExpr getter) {
        return NAME_GETTERS.contains(getter.getNameAsString()) && getter.getScope()
                .flatMap(LocalTypes::typeOf)
                .map(type -> type.replaceAll("<.*", ""))
                .filter(NAMED_TYPES::contains)
                .isPresent();
    }

    /**
     * str.split("_") ... str.equals("x"): к значению уже обращались выше по ходу метода - будь оно null,
     * исключение возникло бы там, и до сравнения дело бы не дошло. Обращение в соседней ветке не считается
     */
    private boolean isDereferencedEarlier(MethodCallExpr call) {
        Expression receiver = call.getScope().orElseThrow();
        return Nodes.enclosingCallable(call).stream()
                .flatMap(callable -> callable.findAll(MethodCallExpr.class).stream())
                .filter(earlier -> earlier != call && earlier.getScope().filter(receiver::equals).isPresent())
                .filter(earlier -> before(earlier, call) && unchanged(receiver, earlier, call))
                .anyMatch(earlier -> alwaysEvaluated(earlier, call));
    }

    private boolean alwaysEvaluated(MethodCallExpr earlier, MethodCallExpr use) {
        Node child = earlier;
        for (Node node = earlier.getParentNode().orElse(null); node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr || node instanceof MethodDeclaration) {
                return false;
            }
            if (node instanceof BlockStmt block) {
                return Nodes.isInside(use, block) && !Nodes.isInNestedScope(use, block);
            }
            if (node instanceof IfStmt branch && child != branch.getCondition()
                    || node instanceof ConditionalExpr condition && child != condition.getCondition()
                    || node instanceof BinaryExpr binary && child == binary.getRight()
                    && (binary.getOperator() == BinaryExpr.Operator.OR || binary.getOperator() == BinaryExpr.Operator.AND)) {
                return false;
            }
            child = node;
        }
        return false;
    }

    private boolean before(Node earlier, Node later) {
        return earlier.getBegin().flatMap(position -> later.getBegin().map(position::isBefore)).orElse(false);
    }

    private boolean unchanged(Expression receiver, Node earlier, MethodCallExpr call) {
        Node owner = Nodes.enclosingCallable(call).orElse(null);
        if (owner == null) {
            return false;
        }
        Expression base = receiver instanceof MethodCallExpr getter ? getter.getScope().orElse(null) : receiver;
        if (owner.findFirst(AssignExpr.class, assignment -> assignment.getTarget().equals(base)
                && before(earlier, assignment) && before(assignment, call)).isPresent()) {
            return false;
        }
        if (!(receiver instanceof MethodCallExpr) || base == null) {
            return true;
        }
        return owner.findFirst(MethodCallExpr.class, operation ->
                before(earlier, operation) && before(operation, call)
                        && (operation.getScope().filter(base::equals).isPresent()
                        && !(operation.getArguments().isEmpty() && GETTER.matcher(operation.getNameAsString()).matches())
                        || operation.getArguments().stream().anyMatch(base::equals))).isEmpty();
    }

    private boolean isNullChecked(MethodCallExpr call) {
        Expression receiver = Nodes.unwrap(call.getScope().orElseThrow());
        String value = receiver.toString();
        return Guards.isProven(call,
                (check, truth) -> NonNullChecks.provesNonNull(check, truth, value) && unchanged(receiver, check, call),
                assertion -> NonNullChecks.assertsNonNull(assertion, value) && unchanged(receiver, assertion, call));
    }
}
