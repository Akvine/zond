package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.web.ServletContracts.Kind;

/** Длина и допустимость содержимого определяются перед отправкой, с учётом сбросов буфера. */
public final class ServletStatus {
    private final ServletContracts findings;
    private final ResponsePath path;
    private final ResponseHeaders headers = new ResponseHeaders();
    private Node lengthSite;
    private Node retrySite;
    private Node statusSite;
    private Node firstWrite;
    private Integer status;
    private long knownBytes;
    private boolean exact = true;
    private boolean closed;

    public ServletStatus(ServletContracts findings, ResponsePath path) {
        this.findings = findings;
        this.path = path;
    }

    public void metadata(MethodCallExpr call) {
        if (call.getArguments().isEmpty()) {
            return;
        }
        String operation = call.getNameAsString();
        Expression first = path.initial(call.getArgument(0));
        if (operation.equals("setStatus") || operation.equals("sendError")) {
            status = ResponseCodes.of(first);
            statusSite = call;
            return;
        }
        if (operation.equals("setContentLength") || operation.equals("setContentLengthLong")) {
            lengthSite = call;
            Long length = ConstantOperations.number(first);
            headers.add(ResponseHeaders.LENGTH, length == null || length < 0 ? null : length.toString());
        } else if (operation.endsWith("Header") && call.getArguments().size() == 2) {
            String name = ResponseHeaders.header(first);
            if (ResponseHeaders.LENGTH.equalsIgnoreCase(name)) {
                lengthSite = call;
            }
            if (ResponseHeaders.RETRY_AFTER.equalsIgnoreCase(name)) {
                retrySite = operation.endsWith("DateHeader") ? null : call;
            }
            headers.apply(call, path);
        }
    }

    public void clearBody() {
        firstWrite = null;
        knownBytes = 0;
        exact = true;
    }

    public boolean hasBody() {
        return firstWrite != null;
    }

    public void close() {
        closed = true;
    }

    public void write(MethodCallExpr call, boolean binary) {
        Long length = count(call, binary);
        if (Long.valueOf(0).equals(length)) {
            return;
        }
        if (firstWrite == null) {
            firstWrite = call;
        }
        if (length == null || length < 0 || Long.MAX_VALUE - knownBytes < length || Nodes.enclosingLoop(call).isPresent()) {
            exact = false;
        } else {
            knownBytes += length;
        }
    }

    private Long count(MethodCallExpr call, boolean binary) {
        if (call.getArguments().isEmpty()) {
            return null;
        }
        String method = call.getNameAsString();
        Expression value = path.initial(call.getArgument(0));
        if (call.getArguments().size() == 3 && method.equals("write")) {
            Long length = ConstantOperations.number(path.initial(call.getArgument(2)));
            if (binary || Long.valueOf(0).equals(length)) {
                return length;
            }
        }
        if (call.getArguments().size() != 1 || method.equals("println")) {
            return null;
        }
        if (binary && method.equals("write")) {
            if (ConstantOperations.number(value) != null) {
                return 1L;
            }
            return ResponseContent.byteLength(value);
        }
        return ConstantValues.evaluate(value).filter(""::equals).isPresent() ? 0L : null;
    }

    public void finish() {
        if (status != null) {
            if (status < 100 || status > 599) {
                findings.add(Kind.STATUS_RANGE, statusSite, "Код " + status + " не является статусом HTTP");
            } else {
                checkBody(status);
            }
        }
        String retry = headers.value(ResponseHeaders.RETRY_AFTER);
        if (retrySite != null && retry != null && !HttpHeaderValues.validRetryAfter(retry)) {
            findings.add(Kind.RETRY_AFTER, retrySite, "Укажите HTTP-дату или целое число секунд без знака");
        }
        String length = headers.value(ResponseHeaders.LENGTH);
        if (lengthSite != null && length != null && firstWrite != null && wrongLength(length)) {
            findings.add(Kind.BYTE_COUNT, lengthSite, "Указан Content-Length " + length
                    + ", проверьте число отправляемых байтов");
        }
    }

    private boolean wrongLength(String length) {
        if (closed && exact) {
            return HttpHeaderValues.wrongLength(length, knownBytes);
        }
        try {
            return Long.parseLong(length.strip()) < knownBytes;
        } catch (NumberFormatException exception) {
            return HttpHeaderValues.wrongLength(length, null);
        }
    }

    private void checkBody(int code) {
        boolean noLength = code < 200 || code == 204;
        if ((noLength || code == 205 || code == 304) && firstWrite != null) {
            findings.add(Kind.NO_BODY, firstWrite, "Статус " + code + " исключает содержимое ответа");
        }
        if (noLength && lengthSite != null && headers.value(ResponseHeaders.LENGTH) != null) {
            findings.add(Kind.FORBIDDEN_LENGTH, lengthSite, "При статусе " + code + " исключите Content-Length");
        }
    }
}
