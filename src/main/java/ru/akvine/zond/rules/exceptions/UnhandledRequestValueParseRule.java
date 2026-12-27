package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.Type;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractTaintRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Taint;
import ru.akvine.zond.rules.support.routes.RequestEnumGuards;
import ru.akvine.zond.rules.support.routes.RequestExceptionHandlers;
import ru.akvine.zond.rules.support.routes.RequestInputs;
import ru.akvine.zond.rules.support.routes.RequestValueValidation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Строку из запроса превращают в перечисление, UUID или дату и не ждут, что она окажется не той.
 * Числа проверяет отдельное правило; здесь - остальные разборы, которые бросают исключение на плохом вводе.
 */
@Component
public class UnhandledRequestValueParseRule extends AbstractTaintRule {
    private static final String VALUE_OF = "valueOf";
    private static final String ENUM = "Enum";
    private static final String UUID = "UUID";
    private static final String FROM_STRING = "fromString";
    private static final String PARSE = "parse";
    private static final Set<String> TEMPORAL_TYPES = Set.of(
            "LocalDate", "LocalDateTime", "LocalTime", "Instant", "OffsetDateTime", "ZonedDateTime", "OffsetTime",
            "YearMonth", "Year", "MonthDay", "Duration", "Period");

    private static final String ILLEGAL_ARGUMENT = "IllegalArgumentException";
    private static final String DATE_TIME_PARSE = "DateTimeParseException";
    private static final Set<String> ANY_HANDLERS = Set.of("RuntimeException", "Exception", "Throwable");
    private static final Set<String> TEMPORAL_HANDLERS = Set.of(DATE_TIME_PARSE, "DateTimeException");

    private static final Set<String> WRAPPERS = Set.of("RuntimeException", "IllegalArgumentException",
            "IllegalStateException", "DateTimeException", "DateTimeParseException");
    // @Pattern на поле запроса: значение проверено по шаблону еще до входа в обработчик
    private static final String PATTERN_ANNOTATION = "Pattern";
    private static final Pattern GETTER = Pattern.compile("^get([A-Z].*)$");
    private static final int VALIDATION_DEPTH = 3;
    private static final int MAX_CALLERS = 128;

    private static final Set<String> PARSERS = Set.of(VALUE_OF, FROM_STRING, PARSE);
    private static final PerSources<Project> INDEX = new PerSources<>();

    public record Project(Set<String> enums, RequestExceptionHandlers handlers, CallGraph graph,
                          ProjectClasses classes) {
    }

    /**
     * @param text      строка, которую разбирают
     * @param exception исключение, которое разбор бросает на неподходящей строке
     */
    public record Parsing(Expression text, String exception) {
    }

    @Override
    public String code() {
        return RuleCodes.UNHANDLED_REQUEST_VALUE_PARSE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет разбор перечисления, UUID или даты из данных запроса без обработки ошибки";
    }

    @Override
    protected Taint.Sink sink() {
        return Taint.Sink.PARSE;
    }

    private Project index(List<SourceFile> sourceFiles, Taint taint) {
        Set<String> declared = new HashSet<>();
        for (SourceFile sourceFile : sourceFiles) {
            sourceFile.nodesOf(EnumDeclaration.class).forEach(found -> declared.add(found.getNameAsString()));
        }
        RequestExceptionHandlers handlers = new RequestExceptionHandlers(sourceFiles, taint.classes());
        return new Project(Set.copyOf(declared), handlers, taint.graph(), taint.classes());
    }

    @Override
    protected List<Violation> check(SourceFile sourceFile, Taint taint) {
        Project project = INDEX.get(taint.graph().sources(), sources -> index(sources, taint));
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            Optional<Parsing> parsing = parsingOf(call, project.enums());
            if (parsing.isEmpty() || parsing.get().text().isStringLiteralExpr()
                    || isExpected(call, parsing.get(), project)) {
                continue;
            }
            taint.findSource(parsing.get().text()).ifPresent(source -> violations.add(
                    finding(sourceFile, call, parsing.get(), source, taint)));
        }
        return violations;
    }

    private Violation finding(SourceFile file, MethodCallExpr call, Parsing parsing,
                              Taint.Source source, Taint taint) {
        String detail = message(call, parsing, source);
        if (source.kind() == Taint.Kind.PROPERTY && !linkedToInput(source, call, taint.graph())) {
            return violation(taint, file, call, detail + " Связь установлена по типу и имени поля."
                    + " Убедитесь, что это тот же объект и его не проверили при заполнении.")
                    .withConfidence(Confidence.SUSPICION);
        }
        return violation(taint, file, call, detail);
    }

    private boolean linkedToInput(Taint.Source source, MethodCallExpr call, CallGraph graph) {
        Optional<MethodDeclaration> target = call.findAncestor(MethodDeclaration.class);
        if (target.isEmpty()) {
            return false;
        }
        Set<MethodDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<MethodDeclaration> pending = new ArrayDeque<>();
        pending.add(target.get());
        while (!pending.isEmpty() && seen.size() < MAX_CALLERS) {
            MethodDeclaration next = pending.remove();
            if (next == source.callable()) {
                return true;
            }
            if (seen.add(next)) {
                graph.callsTo(next).forEach(edge -> pending.add(edge.caller()));
            }
        }
        return false;
    }

    private String message(MethodCallExpr call, Parsing parsing, Taint.Source source) {
        String problem = "'" + call + "' может выбросить " + parsing.exception() + " без обработки ошибки";
        if (source.kind() == Taint.Kind.REQUEST) {
            return problem + " при разборе данных клиента '" + source.text() + "'. Проверьте формат заранее"
                    + " или верните клиенту ошибку запроса (400) вместо ошибки сервера (500).";
        }
        if (source.kind() == Taint.Kind.MESSAGE) {
            return problem + ". Источник — " + source.describe()
                    + ". Проверьте формат сообщения и предусмотрите обработку некорректного значения в потребителе.";
        }
        return problem + ". Источник — " + source.describe()
                + ". Проверьте формат при получении значения или перехватите исключение при разборе.";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.EXCEPTION;
    }

    // Status.valueOf(text), Enum.valueOf(Status.class, text), UUID.fromString(text), LocalDate.parse(text)
    private Optional<Parsing> parsingOf(MethodCallExpr call, Set<String> enums) {
        if (!PARSERS.contains(call.getNameAsString()) || call.getScope().isEmpty() || call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        String owner = MethodCalls.receiverName(call.getScope().get());
        String method = call.getNameAsString();
        int arguments = call.getArguments().size();
        if (VALUE_OF.equals(method) && arguments == 1 && enums.contains(owner)) {
            return Optional.of(new Parsing(call.getArgument(0), ILLEGAL_ARGUMENT));
        }
        if (VALUE_OF.equals(method) && arguments == 2 && ENUM.equals(owner)) {
            return Optional.of(new Parsing(call.getArgument(1), ILLEGAL_ARGUMENT));
        }
        if (MethodCalls.isCallOn(call, UUID, FROM_STRING)) {
            return Optional.of(new Parsing(call.getArgument(0), ILLEGAL_ARGUMENT));
        }
        return PARSE.equals(method) && TEMPORAL_TYPES.contains(owner)
                ? Optional.of(new Parsing(call.getArgument(0), DATE_TIME_PARSE))
                : Optional.empty();
    }

    // Ошибку уже ждут: общий обработчик отвечает на это исключение, вызов стоит в try с подходящим catch
    // либо значение проверено до разбора
    private boolean isExpected(MethodCallExpr call, Parsing parsing, Project project) {
        Set<String> handlers = new HashSet<>(ANY_HANDLERS);
        if (DATE_TIME_PARSE.equals(parsing.exception())) {
            handlers.addAll(TEMPORAL_HANDLERS);
        } else {
            handlers.add(ILLEGAL_ARGUMENT);
        }
        return RequestEnumGuards.checked(call, parsing.text())
                || isCheckedByPattern(parsing.text(), project.classes())
                || isValidatedOnEveryPath(call, RequestInputs.of(parsing.text(), project.graph()),
                        project, handlers);
    }

    // request.getPhone(), где на поле phone класса запроса стоит @Pattern
    private boolean isCheckedByPattern(Expression text, ProjectClasses classes) {
        Expression value = Nodes.unwrap(text);
        if (!value.isMethodCallExpr() || value.asMethodCallExpr().getScope().isEmpty()) {
            return false;
        }
        MethodCallExpr getter = value.asMethodCallExpr();
        Matcher name = GETTER.matcher(getter.getNameAsString());
        if (!name.matches()) {
            return false;
        }
        String property = Character.toLowerCase(name.group(1).charAt(0)) + name.group(1).substring(1);
        return LocalTypes.typeOf(getter.getScope().get())
                .flatMap(classes::find)
                .flatMap(type -> type.getFieldByName(property))
                .filter(field -> Annotations.has(field, PATTERN_ANNOTATION))
                .isPresent();
    }

    // Значение проверено, если проверка стоит перед разбором на каждом пути к нему: в самом методе либо
    // в каждом из тех, кто его вызывает. Один непроверенный путь - и плохая строка дойдет до разбора
    private boolean isValidatedOnEveryPath(MethodCallExpr call, RequestInputs roots, Project project,
                                          Set<String> exceptions) {
        Optional<MethodDeclaration> method = call.findAncestor(MethodDeclaration.class);
        Set<MethodDeclaration> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return method.isPresent() && isValidatedBefore(call, roots, method.get(), VALIDATION_DEPTH,
                visited, project, exceptions);
    }

    private boolean isValidatedBefore(MethodCallExpr site, RequestInputs roots, MethodDeclaration method,
                                      int depth, Set<MethodDeclaration> visited, Project project,
                                      Set<String> exceptions) {
        Set<String> remaining = escaping(site, exceptions);
        if (remaining.isEmpty() || project.handlers().covers(method, remaining)
                || RequestValueValidation.checked(site, roots, project.graph())) {
            return true;
        }
        if (depth == 0 || !visited.add(method)) {
            return false;
        }
        try {
            List<CallGraph.Call> callers = project.graph().callsTo(method);
            return !callers.isEmpty() && callers.stream().allMatch(caller ->
                    isValidatedBefore(caller.site(), roots.caller(caller.site(), method, project.graph()),
                            caller.caller(), depth - 1, visited, project, remaining));
        } finally {
            visited.remove(method);
        }
    }

    // Пустой набор означает, что исключение обработано. При повторном throw проходим к внешнему try.
    private Set<String> escaping(MethodCallExpr call, Set<String> exceptions) {
        Set<String> escaping = exceptions;
        Node child = call;
        Node current = call.getParentNode().orElse(null);
        while (current != null && !(current instanceof BodyDeclaration<?>)) {
            if (current instanceof TryStmt statement && statement.getTryBlock() == child) {
                for (CatchClause clause : statement.getCatchClauses()) {
                    if (catches(clause, escaping)) {
                        escaping = forwarded(clause, escaping);
                        if (escaping.isEmpty()) {
                            return Set.of();
                        }
                        break;
                    }
                }
            }
            child = current;
            current = current.getParentNode().orElse(null);
        }
        return escaping;
    }

    private boolean catches(CatchClause clause, Set<String> exceptions) {
        Type type = clause.getParameter().getType();
        if (type.isUnionType()) {
            return type.asUnionType().getElements().stream()
                    .map(LocalTypes::typeName).anyMatch(exceptions::contains);
        }
        return exceptions.contains(LocalTypes.typeName(type));
    }

    private Set<String> forwarded(CatchClause clause, Set<String> exceptions) {
        if (!(clause.getBody().getStatements().getLast().orElse(null) instanceof ThrowStmt thrown)) {
            return Set.of();
        }
        Expression value = Nodes.unwrap(thrown.getExpression());
        if (value.isNameExpr() && value.asNameExpr().getNameAsString().equals(clause.getParameter().getNameAsString())) {
            return exceptions;
        }
        if (value.isObjectCreationExpr()) {
            String type = value.asObjectCreationExpr().getType().getNameAsString();
            if (WRAPPERS.contains(type)) {
                Set<String> wrapped = new HashSet<>(ANY_HANDLERS);
                wrapped.add(type);
                return wrapped;
            }
        }
        return Set.of();
    }
}
