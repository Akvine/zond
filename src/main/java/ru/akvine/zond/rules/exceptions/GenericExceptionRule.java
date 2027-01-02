package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ThrowStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.MethodSignatures;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class GenericExceptionRule extends AbstractRule {
    private static final String OVERRIDE = "Override";
    private static final String MAIN = "main";
    private static final String PRE_DESTROY = "PreDestroy";

    private static final Set<String> GENERIC_THROWN = Set.of("Exception", "RuntimeException", "Throwable", "Error");
    private static final Set<String> GENERIC_DECLARED = Set.of("Exception", "Throwable");

    @Override
    public String code() {
        return RuleCodes.GENERIC_EXCEPTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет слишком общие исключения: throw new RuntimeException и throws Exception";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();

        for (ThrowStmt throwStmt : sourceFile.nodesOf(ThrowStmt.class)) {
            if (throwStmt.getExpression().isObjectCreationExpr() && !TestClasses.isFixture(sourceFile, throwStmt)) {
                String type = throwStmt.getExpression().asObjectCreationExpr().getType().getNameAsString();
                if (GENERIC_THROWN.contains(type) && !preventsInstantiation(throwStmt)) {
                    violations.add(reportThrow(sourceFile, throwStmt, type));
                }
            }
        }

        // У переопределенного метода и у main сигнатуру диктует не автор; в тестах throws Exception - норма
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            if (method.getThrownExceptions().isEmpty() || Annotations.has(method, OVERRIDE) || MAIN.equals(method.getNameAsString())
                    || TestClasses.isFixture(sourceFile, method) || MethodSignatures.inherited(method)) {
                continue;
            }
            // Метод, который вызывает контейнер (@Bean, @PostConstruct, @PreDestroy): ловить его исключения
            // некому, кроме самого контейнера. Метод функционального интерфейса обязан принять любую лямбду
            if (CodeContexts.isStartupMethod(method) || Annotations.has(method, PRE_DESTROY)
                    || CodeContexts.isFunctionalInterfaceMethod(method)) {
                continue;
            }
            // Обработчик запроса, слушатель, задача по расписанию, совет аспекта: вызывающего кода в проекте
            // у них нет, исключение получит библиотека
            if (CodeContexts.isCalledByFramework(method)) {
                continue;
            }
            method.getThrownExceptions().stream()
                    .map(LocalTypes::typeName)
                    .filter(GENERIC_DECLARED::contains)
                    .findFirst()
                    .filter(type -> !isForced(method))
                    .ifPresent(type -> violations.add(violation(sourceFile, method,
                            "Метод '" + method.getNameAsString() + "' объявляет throws " + type
                                    + ". Если вызывающему коду важно различать виды отказов,"
                                    + " уточните типы исключений в контракте.")));
        }

        violations.sort(Comparator.comparingInt(Violation::line));
        return violations;
    }

    private boolean preventsInstantiation(ThrowStmt thrown) {
        if (!(Nodes.enclosingCallable(thrown).orElse(null) instanceof ConstructorDeclaration constructor)
                || !constructor.isPrivate() || !constructor.getParameters().isEmpty()
                || constructor.getBody().getStatements().size() != 1
                || !(constructor.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
            return false;
        }
        return owner.getConstructors().size() == 1 && !owner.getMethods().isEmpty()
                && owner.getMethods().stream().allMatch(MethodDeclaration::isStatic)
                && owner.getFields().stream().allMatch(field -> field.isStatic());
    }

    private Violation reportThrow(SourceFile file, ThrowStmt statement, String type) {
        if (ExecutionSources.test(file)) {
            return violation(file, statement, "Тестовая утилита выбрасывает " + type
                    + ". Если проверяется конкретный вид отказа, сохраните его тип.").withConfidence(Confidence.SUSPICION);
        }
        return violation(file, statement, "throw new " + type + "(...) задаёт общий тип ошибки."
                + " Для отдельных сценариев обработки рассмотрите более конкретный тип.");
    }

    /**
     * Общее исключение в throws навязано тем, что метод вызывает или бросает: {@code http.build()},
     * {@code callable.call()}, {@code joinPoint.proceed()} сами объявлены с throws Exception, а
     * {@code throw failure} пробрасывает переданное исключение как есть. Перечислить конкретные исключения
     * здесь нечем. Свой метод с throws Exception дает свою находку - на нем самом
     */
    private boolean isForced(MethodDeclaration method) {
        if (method.getBody().isEmpty()) {
            return false;
        }
        for (MethodCallExpr call : method.getBody().get().findAll(MethodCallExpr.class)) {
            if (isOutside(call, method) || Nodes.isInNestedScope(call, method)) {
                continue;
            }
            Set<String> thrown = Types.thrownBy(call).orElseGet(() -> declaredExceptions(call, method));
            if (thrown.stream().anyMatch(GENERIC_DECLARED::contains) && escapes(call, method, thrown)) {
                return true;
            }
        }
        for (ThrowStmt thrown : method.getBody().get().findAll(ThrowStmt.class)) {
            if (!isOutside(thrown, method) && thrown.getExpression().isNameExpr() && isGenericVariable(thrown)) {
                return true;
            }
        }
        return false;
    }

    private Set<String> declaredExceptions(MethodCallExpr call, MethodDeclaration method) {
        if (call.getNameAsString().equals("proceed") && call.getArguments().size() <= 1
                && call.getScope().filter(receiver ->
                LibraryTypes.isType(receiver, "org.aspectj.lang.ProceedingJoinPoint")).isPresent()) {
            return Set.of("Throwable");
        }
        return thrownByOwnMethod(call, method);
    }

    private boolean escapes(MethodCallExpr call, MethodDeclaration method, Set<String> exceptions) {
        // catch (Exception) не перехватывает все значения объявленного Throwable.
        Set<String> handlers = exceptions.contains("Throwable") ? Set.of("Throwable") : GENERIC_DECLARED;
        Optional<CatchClause> handler = CodeContexts.catchingClause(call, handlers);
        if (handler.isEmpty()) {
            return true;
        }
        CatchClause clause = handler.get();
        if (clause.getParameter().getType().isUnionType()) {
            return false;
        }
        return clause.getBody().findAll(ThrowStmt.class).stream()
                .filter(thrown -> !Nodes.isInNestedScope(thrown, method)
                        && !CodeContexts.isCaught(thrown, handlers))
                .map(ThrowStmt::getExpression).map(Nodes::unwrap)
                .anyMatch(value -> value.isNameExpr() && value.asNameExpr().getNameAsString()
                        .equals(clause.getParameter().getNameAsString()));
    }

    // Лямбда и анонимный класс внутри метода - отдельный код со своими правилами об исключениях
    private boolean isOutside(Node node, MethodDeclaration method) {
        return Nodes.enclosingCallable(node).orElse(null) != method;
    }

    private Set<String> thrownByOwnMethod(MethodCallExpr call, MethodDeclaration method) {
        TypeDeclaration<?> owner;
        if (call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()) {
            owner = call.getScope().flatMap(LocalTypes::typeOf)
                    .flatMap(name -> ProjectDeclarations.of(call).find(name, call)).orElse(null);
        } else {
            owner = method.findAncestor(TypeDeclaration.class).orElse(null);
        }
        if (owner == null) {
            return Set.of();
        }
        List<MethodDeclaration> matching = owner.getMethodsByName(call.getNameAsString()).stream()
                .filter(own -> own != method && MethodCalls.matches(own, call)).toList();
        if (matching.size() != 1) {
            return Set.of();
        }
        return matching.getFirst().getThrownExceptions().stream().map(LocalTypes::typeName).collect(Collectors.toSet());
    }

    // throw failure, где failure - параметр, поле или переменная типа Exception. Исключение из своего же catch
    // компилятор пробрасывает с точным типом, и общего throws оно не требует
    private boolean isGenericVariable(ThrowStmt thrown) {
        return LocalTypes.findDeclaration(thrown.getExpression())
                .filter(declaration -> declaration.findAncestor(CatchClause.class)
                        .filter(clause -> clause.getParameter() == declaration)
                        .isEmpty())
                .flatMap(LocalTypes::declaredType)
                .filter(GENERIC_DECLARED::contains)
                .isPresent();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.EXCEPTION;
    }
}
