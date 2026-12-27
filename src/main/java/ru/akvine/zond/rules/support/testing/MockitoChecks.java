package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Единый разбор Mockito, включая BDD API и проверки в коде тестовых помощников. */
public final class MockitoChecks {
    public enum Kind {
        SPY, MIXED, CAPTOR, UNBOX, RANGE, RESULT, EXCEPTION, UNFINISHED
    }

    public record Finding(MethodCallExpr call, String detail) {
    }

    private static final Set<String> LIMITS = Set.of("times", "atMost", "atLeast", "calls", "timeout", "after");
    private final Map<Kind, List<Finding>> findings = new EnumMap<>(Kind.class);

    private MockitoChecks(ScanContext context) {
        for (SourceFile source : context.sources()) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                String name = call.getNameAsString();
                if (LIMITS.contains(name)) {
                    range(call);
                } else if (name.equals("getValue") && MockitoCapture.missing(call)) {
                    report(Kind.CAPTOR, call, "Сначала проверьте реальный вызов с capture(). Проверка never() "
                            + "или times(0) не сохраняет аргумент.");
                } else {
                    MockitoCall invocation = MockitoCall.parse(call);
                    if (invocation != null) {
                        check(invocation);
                    }
                }
            }
        }
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        MockitoChecks result = context.indexes().module(MockitoChecks.class, () -> new MockitoChecks(context));
        for (Finding finding : result.findings.getOrDefault(kind, List.of())) {
            scan.reportAt(finding.call(), finding.detail());
        }
    }

    private void check(MockitoCall invocation) {
        MethodCallExpr method = invocation.method();
        if (MockitoArguments.mixed(method)) {
            report(Kind.MIXED, method, "Используйте сопоставители для всех аргументов вызова "
                    + method.getNameAsString() + " или ни для одного. Для обычного значения подходит eq(value).");
            return;
        }
        MethodDeclaration target = invocation.signature();
        if (target != null && MockitoArguments.nullUnboxed(method, target)) {
            report(Kind.UNBOX, method, "До передачи управления Mockito возможен NullPointerException. "
                    + "Выберите сопоставитель для нужного примитива, например anyInt() или intThat(...).");
            return;
        }
        if (invocation.eager() && MockitoSymbols.spy(invocation.receiver())) {
            report(Kind.SPY, method, "При вычислении аргумента настройки может выполниться "
                    + method.getNameAsString() + ". Для подмены без вызова используйте doReturn(...).when(spy)."
                    + method.getNameAsString() + "(...).");
        }
        MethodCallExpr answer = invocation.answer();
        if (answer == null) {
            if (invocation.eager() && invocation.arrangement().getParentNode().orElse(null) instanceof ExpressionStmt) {
                report(Kind.UNFINISHED, invocation.arrangement(), "Укажите ответ через thenReturn, thenThrow "
                        + "или их BDD-аналоги. Для проверки вызова применяйте verify.");
            }
        } else if (target != null) {
            if (MockitoAnswers.incompatible(answer, target)) {
                report(Kind.RESULT, answer, "Тип результата " + target.getNameAsString() + " — "
                        + target.getTypeAsString() + ". Уточните возвращаемое значение или используйте doNothing для void.");
            } else if (MockitoAnswers.checked(answer, target)) {
                report(Kind.EXCEPTION, answer, "Метод " + target.getNameAsString()
                        + " не объявляет это проверяемое исключение или его базовый класс в throws.");
            }
        }
    }

    private void range(MethodCallExpr call) {
        if (call.getArguments().size() == 1 && MockitoSymbols.api(call)
                && ConstantValues.evaluate(call.getArgument(0)).orElse(null) instanceof Number number) {
            boolean positive = call.getNameAsString().equals("calls");
            if (number.longValue() < (positive ? 1 : 0)) {
                report(Kind.RANGE, call, positive ? "calls требует положительного числа вызовов."
                        : "Аргумент " + call.getNameAsString() + " должен быть неотрицательным.");
            }
        }
    }

    private void report(Kind kind, MethodCallExpr call, String detail) {
        if (Nodes.enclosingCallable(call).filter(owner -> ConstantValues.isUnreachable(call, owner)).isEmpty()) {
            findings.computeIfAbsent(kind, key -> new ArrayList<>()).add(new Finding(call, detail));
        }
    }
}
