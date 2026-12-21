package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithSimpleName;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.flow.FlowLibrary;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class NullInsteadOfEmptyCollectionRule extends AbstractRule implements ProjectRule {
    private static final Set<String> COLLECTION_TYPES = Set.of(
            "List", "Set", "Map", "Collection", "Iterable", "Queue", "Deque", "SortedSet", "SortedMap", "Stream");
    private static final String ARRAY_SUFFIX = "[]";
    private static final String NULLABLE = "Nullable";
    private static final Pattern RETURNS_NULL = Pattern.compile("@return\\b[^@]*\\bnull\\b");
    private static final String FILTER = "filter";
    // filter(Objects::nonNull), filter(value -> value != null)
    private static final Pattern NOT_NULL_FILTER = Pattern.compile("nonNull|!= null");
    // Objects.requireNonNull(x), Optional.ofNullable(x), ObjectUtils.defaultIfNull(x, other), emptyIfNull(x)
    private static final Pattern NULL_HANDLERS = Pattern.compile(
            "requireNonNull\\w*|ofNullable|defaultIfNull|firstNonNull|emptyIfNull|nullToEmpty|\\w*OrEmpty");

    @Override
    public String code() {
        return RuleCodes.NULL_INSTEAD_OF_EMPTY_COLLECTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет return null в методах, которые возвращают коллекцию или массив";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> files) {
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : files) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                inspect(files, source, method, violations);
            }
        }
        return violations;
    }

    private void inspect(List<SourceFile> files, SourceFile source, MethodDeclaration method,
                         List<Violation> violations) {
        String type = LocalTypes.typeName(method.getType());
        if (!COLLECTION_TYPES.contains(type) && !type.endsWith(ARRAY_SUFFIX)) {
            return;
        }
        List<ReturnStmt> results = method.findAll(ReturnStmt.class, statement ->
                statement.getExpression().filter(Expression::isNullLiteralExpr).isPresent()
                        && !Nodes.isInNestedScope(statement, method) && !isNullPassThrough(statement, method));
        if (results.isEmpty() || documentsNull(method) || TestClasses.isFixture(source, method)
                || TestClasses.isAnonymousBeanStub(source, method)
                || isCheckedByEveryCaller(method) || scheduledOnly(method, files)) {
            return;
        }
        for (ReturnStmt returned : results) {
            if (!converterRoundTrip(method, returned)) {
                String empty = type.endsWith(ARRAY_SUFFIX) ? "пустой массив" : "пустой результат";
                violations.add(violation(source, returned, "Метод '" + method.getNameAsString()
                        + "' возвращает null. Если это отдельное состояние, укажите его в контракте."
                        + " Иначе верните " + empty + ", чтобы вызывающий код мог безопасно его обойти."));
            }
        }
    }

    private boolean scheduledOnly(MethodDeclaration method, List<SourceFile> files) {
        if (!Annotations.has(method, "Scheduled") || !method.getParameters().isEmpty()) {
            return false;
        }
        String name = method.getNameAsString();
        return files.stream().noneMatch(source -> source.nodesOf(MethodCallExpr.class).stream()
                .anyMatch(call -> call.getArguments().isEmpty() && call.getNameAsString().equals(name))
                || source.nodesOf(MethodReferenceExpr.class).stream()
                .anyMatch(reference -> reference.getIdentifier().equals(name)));
    }

    private boolean converterRoundTrip(MethodDeclaration method, ReturnStmt result) {
        if (!method.getNameAsString().equals("convertToEntityAttribute") || !onEmptyInput(method, result)
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration converter)
                || converter.getImplementedTypes().stream().noneMatch(type ->
                type.getNameAsString().equals("AttributeConverter")
                        && (LibraryTypes.isType(type, "jakarta.persistence.AttributeConverter")
                        || LibraryTypes.isType(type, "javax.persistence.AttributeConverter")))) {
            return false;
        }
        return converter.getMethodsByName("convertToDatabaseColumn").stream()
                .anyMatch(writer -> writer.findFirst(ReturnStmt.class, statement ->
                        statement.getExpression().filter(Expression::isNullLiteralExpr).isPresent()
                                && !Nodes.isInNestedScope(statement, writer) && onEmptyInput(writer, statement)).isPresent());
    }

    private boolean onEmptyInput(MethodDeclaration method, ReturnStmt result) {
        Node branch = result.getParentNode().orElse(null);
        if (branch instanceof BlockStmt block && block.getStatements().size() == 1) {
            branch = block.getParentNode().orElse(null);
        }
        if (method.getParameters().size() != 1 || !(branch instanceof IfStmt check)
                || (result != check.getThenStmt() && !Nodes.isInside(result, check.getThenStmt()))
                || !(Nodes.unwrap(check.getCondition()) instanceof MethodCallExpr call)
                || !Set.of("isEmpty", "isBlank").contains(call.getNameAsString())) {
            return false;
        }
        Expression input = call.getArguments().isEmpty() ? call.getScope().orElse(null)
                : call.getArguments().size() == 1 ? call.getArgument(0) : null;
        return input != null && LocalTypes.findDeclaration(input).orElse(null) == method.getParameter(0);
    }

    // @Nullable либо "@return границы диапазона; null, если сравнение истинным быть не может": null - часть
    // описанного договора, у него свой смысл, и пустой массив его не заменит
    private boolean documentsNull(MethodDeclaration method) {
        return Annotations.has(method, NULLABLE) || method.getJavadocComment()
                .map(comment -> comment.getContent())
                .filter(text -> RETURNS_NULL.matcher(text).find())
                .isPresent();
    }

    // Закрытый метод, результат которого проверяют на null в каждом месте вызова: null здесь - условный знак
    // «значения нет», о котором знает весь вызывающий код (он в этом же файле). Забыть проверку некому
    private boolean isCheckedByEveryCaller(MethodDeclaration method) {
        Optional<CompilationUnit> unit = method.findCompilationUnit();
        if (!method.isPrivate() || unit.isEmpty()) {
            return false;
        }
        String name = method.getNameAsString();
        List<Expression> uses = new ArrayList<>();
        for (MethodCallExpr call : unit.get().findAll(MethodCallExpr.class)) {
            if (call.getNameAsString().equals(name) && call.getArguments().size() == method.getParameters().size()) {
                uses.add(call);
            }
        }
        for (MethodReferenceExpr reference : unit.get().findAll(MethodReferenceExpr.class)) {
            if (reference.getIdentifier().equals(name)) {
                uses.add(reference);
            }
        }
        return !uses.isEmpty() && uses.stream().allMatch(this::isResultCheckedForNull);
    }

    private boolean isResultCheckedForNull(Expression use) {
        Node parent = outerOf(use);
        if (use.isMethodReferenceExpr()) {
            // .map(Meta::sanitize).filter(Objects::nonNull)
            return parent instanceof MethodCallExpr mapping && outerOf(mapping) instanceof MethodCallExpr next
                    && next.getScope().filter(scope -> Nodes.unwrap(scope) == mapping).isPresent()
                    && FILTER.equals(next.getNameAsString())
                    && NOT_NULL_FILTER.matcher(next.getArguments().toString()).find();
        }
        if (isNullCheck(parent, use) || acceptsDefaultManagers(parent, use)) {
            return true;
        }
        Optional<String> variable = Optional.empty();
        if (parent instanceof VariableDeclarator declarator) {
            variable = Optional.of(declarator.getNameAsString());
        } else if (parent instanceof AssignExpr assignment && assignment.getTarget().isNameExpr()) {
            variable = Optional.of(assignment.getTarget().asNameExpr().getNameAsString());
        }
        Node owner = use.findAncestor(MethodDeclaration.class).map(Node.class::cast).orElse(null);
        if (owner == null) {
            owner = use.findAncestor(ConstructorDeclaration.class).map(Node.class::cast).orElse(null);
        }
        if (variable.isEmpty() || owner == null) {
            return false;
        }
        String checked = variable.get();
        List<NameExpr> mentions = owner.findAll(NameExpr.class, reference ->
                reference.getNameAsString().equals(checked)
                        && (!(parent instanceof VariableDeclarator)
                        || LocalTypes.findDeclaration(reference).orElse(null) == parent));
        if (mentions.size() == 1 && acceptsDefaultManagers(outerOf(mentions.getFirst()), mentions.getFirst())) {
            return true;
        }
        return mentions.stream().anyMatch(mention -> isNullCheck(outerOf(mention), mention));
    }

    // В первых двух аргументах SSLContext.init значение null выбирает системные настройки.
    private boolean acceptsDefaultManagers(Node parent, Expression use) {
        return parent instanceof MethodCallExpr init && init.getNameAsString().equals("init")
                && init.getArguments().size() == 3 && init.getScope()
                .filter(scope -> LibraryTypes.isType(scope, "javax.net.ssl.SSLContext")).isPresent()
                && (Nodes.unwrap(init.getArgument(0)) == use || Nodes.unwrap(init.getArgument(1)) == use);
    }

    // value == null, Objects.nonNull(value), Optional.ofNullable(value), CollectionUtils.isEmpty(value)
    private boolean isNullCheck(Node parent, Expression value) {
        if (parent instanceof BinaryExpr comparison) {
            boolean isEquality = comparison.getOperator() == BinaryExpr.Operator.EQUALS
                    || comparison.getOperator() == BinaryExpr.Operator.NOT_EQUALS;
            boolean withNull = comparison.getLeft().isNullLiteralExpr() || comparison.getRight().isNullLiteralExpr();
            return isEquality && withNull;
        }
        if (!(parent instanceof MethodCallExpr check)) {
            return false;
        }
        boolean isArgument = check.getArguments().stream().anyMatch(argument -> Nodes.unwrap(argument) == value);
        String method = check.getNameAsString();
        return isArgument && (FlowLibrary.isTrueForNull(method) || FlowLibrary.isFalseForNull(method)
                || NULL_HANDLERS.matcher(method).matches());
    }

    // Ближайший узел, который не скобки и не приведение типа
    private Node outerOf(Expression expression) {
        Node parent = expression.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr || parent instanceof CastExpr) {
            parent = parent.getParentNode().orElse(null);
        }
        return parent;
    }

    // if (source == null) return null: на пустой ввод - пустой результат. Кто передал объект, null не получит
    private boolean isNullPassThrough(ReturnStmt returned, MethodDeclaration method) {
        Set<String> parameters = method.getParameters().stream()
                .map(NodeWithSimpleName::getNameAsString)
                .collect(Collectors.toSet());
        // if (...) return null; либо if (...) { return null; }
        Optional<Node> branch = returned.getParentNode()
                .filter(parent -> parent instanceof BlockStmt block && block.getStatements().size() == 1)
                .flatMap(Node::getParentNode)
                .or(returned::getParentNode);
        return branch
                .filter(parent -> parent instanceof IfStmt)
                .map(parent -> (IfStmt) parent)
                .filter(ifStmt -> ifStmt.getThenStmt() == returned || ifStmt.getThenStmt().getChildNodes().contains(returned))
                .filter(ifStmt -> isParameterNullCheck(ifStmt.getCondition(), parameters))
                .isPresent();
    }

    // source == null, а также a == null || b == null по параметрам
    private boolean isParameterNullCheck(Expression condition, Set<String> parameters) {
        Expression value = Nodes.unwrap(condition);
        if (!value.isBinaryExpr()) {
            return false;
        }
        BinaryExpr binary = value.asBinaryExpr();
        if (binary.getOperator() == BinaryExpr.Operator.OR) {
            return isParameterNullCheck(binary.getLeft(), parameters) && isParameterNullCheck(binary.getRight(), parameters);
        }
        return binary.getOperator() == BinaryExpr.Operator.EQUALS
                && (isParameter(binary.getLeft(), parameters) && binary.getRight().isNullLiteralExpr()
                || isParameter(binary.getRight(), parameters) && binary.getLeft().isNullLiteralExpr());
    }

    private boolean isParameter(Expression expression, Set<String> parameters) {
        return expression.isNameExpr() && parameters.contains(expression.asNameExpr().getNameAsString());
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
