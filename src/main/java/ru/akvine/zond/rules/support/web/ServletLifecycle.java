package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.web.ServletCalls.Event;
import ru.akvine.zond.rules.support.web.ServletContracts.Kind;

import java.util.Set;

/** Изменения одного запроса или ответа на одном достижимом пути. */
public final class ServletLifecycle {
    public enum Mode {
        UNSET, BINARY, TEXT
    }

    private static final Set<String> BEFORE_COMMIT = Set.of("reset", "resetBuffer", "sendError", "sendRedirect",
            "forward", "setBufferSize", "setTrailerFields");
    private static final Set<String> WRITES = Set.of("write", "print", "println", "append", "printf", "format");

    private final ServletContracts findings;
    private final ResponsePath path;
    private ServletStatus status;
    private Mode mode = Mode.UNSET;
    private boolean parameters;
    private boolean committed;
    private boolean terminal;
    private boolean failed;
    private String encoding;
    private String completedBy;

    public ServletLifecycle(ServletContracts findings, ResponsePath path) {
        this.findings = findings;
        this.path = path;
        this.status = new ServletStatus(findings, path);
    }

    public void apply(Event event, boolean request) {
        if (failed) {
            return;
        }
        MethodCallExpr call = event.call();
        String operation = event.operation();
        if (operation.equals("isCommitted")) {
            if (committed) {
                path.observe(call, true);
            }
            return;
        }
        if (operation.equals("getWriter") || operation.equals("getReader")) {
            select(call, request, Mode.TEXT);
            return;
        }
        if (operation.equals("getInputStream") || operation.equals("getOutputStream")) {
            select(call, request, Mode.BINARY);
            return;
        }
        if (operation.equals("setCharacterEncoding")) {
            encoding(call, request);
            return;
        }
        if (request) {
            parameters |= operation.startsWith("getParameter");
            return;
        }
        if (WRITES.contains(operation)) {
            if (terminal) {
                findings.add(Kind.TERMINATED, call, "После " + completedBy
                        + " контейнер завершает ответ. Завершите и выполнение обработчика");
            } else {
                status.write(call, mode == Mode.BINARY);
            }
            return;
        }
        if (operation.equals("flush") || operation.equals("close") || operation.equals("flushBuffer")) {
            if (operation.equals("close")) {
                status.close();
            }
            commit(operation, false);
            return;
        }
        if (committed) {
            if (BEFORE_COMMIT.contains(operation)) {
                findings.add(Kind.COMMITTED, call, operation + " после " + completedBy + " может вызвать IllegalStateException");
                failed = true;
            } else {
                findings.add(Kind.METADATA, call, "Вызов " + operation + " после " + completedBy
                        + " уже не изменит отправленные клиенту заголовки");
            }
            return;
        }
        beforeCommit(call, operation);
    }

    private void select(MethodCallExpr call, boolean request, Mode selected) {
        if (mode != Mode.UNSET && mode != selected) {
            Kind kind = request ? Kind.INPUT : Kind.OUTPUT;
            String advice = request ? "Выберите один способ чтения тела запроса во избежание IllegalStateException"
                    : "Используйте один поток вывода. После resetBuffer() смена потока вызовет IllegalStateException";
            findings.add(kind, call, advice);
            failed = true;
        } else {
            mode = selected;
        }
    }

    private void encoding(MethodCallExpr call, boolean request) {
        if (call.getArguments().size() != 1) {
            return;
        }
        Expression value = path.initial(call.getArgument(0));
        String desired = ConstantValues.evaluate(value).filter(String.class::isInstance)
                .map(String.class::cast).orElse(null);
        if ((encoding != null && encoding.equalsIgnoreCase(desired)) || value.isNullLiteralExpr()) {
            return;
        }
        if (mode == Mode.TEXT || parameters || committed) {
            String detail = request ? "Укажите кодировку до обращения к параметрам или getReader()"
                    : "Укажите кодировку до getWriter() и отправки заголовков";
            findings.add(Kind.ENCODING, call, detail);
        } else {
            encoding = desired;
        }
    }

    private void beforeCommit(MethodCallExpr call, String operation) {
        switch (operation) {
            case "sendError", "sendRedirect", "forward" -> {
                status.clearBody();
                if (operation.equals("sendError")) {
                    status.metadata(call);
                } else {
                    status = new ServletStatus(findings, path);
                }
                commit(operation, true);
            }
            case "reset" -> {
                mode = Mode.UNSET;
                status = new ServletStatus(findings, path);
                encoding = null;
            }
            case "resetBuffer" -> status.clearBody();
            case "setBufferSize" -> {
                if (status.hasBody()) {
                    findings.add(Kind.BUFFER, call, "Вызовите setBufferSize до первой записи данных, иначе возможен IllegalStateException");
                    failed = true;
                }
            }
            default -> status.metadata(call);
        }
    }

    private void commit(String operation, boolean endsResponse) {
        if (!committed) {
            completedBy = operation;
        }
        committed = true;
        terminal |= endsResponse;
    }

    public void finish() {
        status.finish();
    }
}
