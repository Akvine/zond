package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Строит факты об ответах контроллеров один раз для всех правил. В индексе остаются только места нарушений. */
public final class ResponseContracts {
    public enum Kind {
        NO_BODY, STATUS_RANGE, PROBLEM, ALLOW, CHALLENGE, FORBIDDEN_LENGTH, SUCCESS_ERROR, PROTOCOL,
        INPUT, RETRY_AFTER, REASON, CONFLICT, CREATED, BYTE_COUNT
    }

    public record Finding(Node node, String detail) {
    }

    private static final PerSources<ResponseContracts> INDEX = new PerSources<>();
    private static final Map<String, Integer> PROTOCOL = Map.of("HttpRequestMethodNotSupportedException", 405,
            "HttpMediaTypeNotSupportedException", 415, "HttpMediaTypeNotAcceptableException", 406,
            "MethodNotAllowedException", 405, "UnsupportedMediaTypeStatusException", 415,
            "NotAcceptableStatusException", 406);
    private static final Set<String> INVALID_INPUT = Set.of("MethodArgumentNotValidException", "WebExchangeBindException",
            "MethodArgumentTypeMismatchException", "MissingServletRequestParameterException", "MissingServletRequestPartException",
            "HttpMessageNotReadableException", "MissingRequestHeaderException", "MissingRequestCookieException",
            "ServerWebInputException", "MissingRequestValueException");
    private final Map<Kind, List<Finding>> findings = new EnumMap<>(Kind.class);

    private ResponseContracts(List<SourceFile> sources) {
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                WebHandler handler = WebHandler.of(method);
                if (handler != null) {
                    check(handler);
                }
            }
        }
    }

    public static void inspect(Review scan, Kind kind) {
        ServletContracts.http(scan, kind);
        ResponseContracts contracts = INDEX.get(scan.context().sources(), ResponseContracts::new);
        for (Finding finding : contracts.findings.getOrDefault(kind, List.of())) {
            scan.reportAt(finding.node(), finding.detail());
        }
    }

    private void check(WebHandler handler) {
        List<WebReply> branches = new ArrayList<>();
        for (ReturnStmt result : handler.method().findAll(ReturnStmt.class)) {
            if (result.getExpression().isPresent() && !Nodes.isInNestedScope(result, handler.method())) {
                branches.addAll(ResponsePath.branches(handler, result.getExpression().get()));
            }
        }
        // При разных статусах в ветвях аннотация может задавать только значение по умолчанию.
        boolean oneCode = branches.stream().map(WebReply::status).distinct().limit(2).count() == 1;
        for (WebReply reply : branches) {
            if (handler.reason() && reply.content().present()) {
                add(Kind.REASON, reply.site(), "Spring MVC завершает ответ через sendError. Верните ResponseEntity"
                        + " без reason или уберите тело ответа");
                continue;
            }
            if (oneCode && handler.statusOnMethod() && reply.explicit() && handler.declared() != null
                    && reply.status() != null && !handler.declared().equals(reply.status())) {
                add(Kind.CONFLICT, reply.site(), "В аннотации " + handler.declared() + ", при возврате ResponseEntity "
                        + reply.status() + ". Оставьте один источник статуса");
            }
            headers(reply);
            if (reply.status() != null) {
                status(handler, reply);
            }
        }
    }

    private void headers(WebReply reply) {
        String retry = reply.headers().value(ResponseHeaders.RETRY_AFTER);
        if (retry != null && !HttpHeaderValues.validRetryAfter(retry)) {
            add(Kind.RETRY_AFTER, reply.site(), "Укажите неотрицательное целое число секунд или дату HTTP");
        }
        String length = reply.headers().value(ResponseHeaders.LENGTH);
        Long bytes = reply.content().bytes();
        if (HttpHeaderValues.wrongLength(length, bytes)) {
            String actual = bytes != null ? "Тело содержит " + bytes + " байт. " : "";
            add(Kind.BYTE_COUNT, reply.site(), actual + "Проверьте длину передаваемых байтов или доверьте её расчёт серверу");
        }
    }

    private void status(WebHandler handler, WebReply reply) {
        int status = reply.status();
        Expression site = reply.site();
        if (status < 100 || status > 599) {
            add(Kind.STATUS_RANGE, site, "Код " + status + " не является статусом HTTP");
            return;
        }
        boolean noLength = status < 200 || status == 204;
        if ((noLength || status == 205 || status == 304) && reply.content().present()) {
            add(Kind.NO_BODY, site, "Статус " + status + " исключает содержимое ответа. Проверьте статус или верните build()");
        }
        if (noLength && reply.headers().includes(ResponseHeaders.LENGTH)) {
            add(Kind.FORBIDDEN_LENGTH, site, "Уберите Content-Length при статусе " + status + ", даже если длина равна нулю");
        }
        Integer problem = reply.content().problem();
        if (problem != null && problem != status) {
            add(Kind.PROBLEM, site, "Клиент получит статус " + status + ", а в описании проблемы указан " + problem
                    + ". Используйте единое значение статуса или ResponseEntity.of(problem).build()");
        }
        if (status == 405 && reply.headers().missing(ResponseHeaders.ALLOW)) {
            add(Kind.ALLOW, site, "Укажите поддерживаемые методы через allow(...) или проверьте, где добавляется Allow");
        }
        if (status == 401 && (reply.headers().missing(ResponseHeaders.CHALLENGE)
                || blank(reply.headers().value(ResponseHeaders.CHALLENGE)))) {
            add(Kind.CHALLENGE, site, "Проверьте формирование WWW-Authenticate в обработчике, фильтре или шлюзе");
        }
        if (status == 201 && handler.verb().equals("POST") && reply.headers().missing(ResponseHeaders.LOCATION)) {
            add(Kind.CREATED, site, "Если адрес нового ресурса отличается от адреса POST, верните его в Location");
        }
        if (handler.exceptionHandler()) {
            exception(handler, reply);
        }
    }

    private void exception(WebHandler handler, WebReply reply) {
        int status = reply.status();
        if (status >= 200 && status < 300 && reply.content().problem() == null) {
            add(Kind.SUCCESS_ERROR, reply.site(), "При обработке исключения возвращается " + status
                    + ". Убедитесь, что такой результат согласован с клиентом и не скрывает ошибку");
        }
        if (handler.failures().size() == 1) {
            String failure = handler.failures().getFirst();
            Integer expected = PROTOCOL.get(failure);
            if (expected != null && expected != status) {
                add(Kind.PROTOCOL, reply.site(), failure + " соответствует статусу " + expected
                        + ", а обработчик возвращает " + status);
            }
        }
        if (status >= 500 && !handler.failures().isEmpty() && handler.failures().stream().allMatch(INVALID_INPUT::contains)) {
            add(Kind.INPUT, reply.site(), "Клиент получает " + status
                    + " и может повторить запрос без исправлений. Проверьте, нужен ли здесь ответ 4xx");
        }
    }

    private static boolean blank(String text) {
        return text != null && text.isBlank();
    }

    private void add(Kind kind, Node node, String detail) {
        findings.computeIfAbsent(kind, key -> new ArrayList<>()).add(new Finding(node, detail));
    }
}
