package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Синхронные HTTP-вызовы: RestTemplate, WebClient, HTTP-клиенты JDK и Apache, Feign и Spring HTTP Interface
 */
@UtilityClass
public class HttpCalls {
    // HTTP-клиент узнаем по типу, а если тип определить не удалось - по имени объекта либо по характерному методу
    private static final Set<String> HTTP_CLIENT_TYPES = Set.of(
            "RestTemplate", "RestOperations", "WebClient", "RestClient", "HttpClient", "CloseableHttpClient",
            "OkHttpClient");

    // У URL сетевые только openStream() и openConnection(), а не getHost() или getPath()
    private static final Set<String> URL_TYPES = Set.of("URL", "URLConnection");

    // Имя, которое говорит об HTTP само
    // Имя кончается на клиента: httpClient, paymentRestTemplate. httpClientDefinition, httpClientConfig - его
    // описание или настройки, а не сам клиент
    private static final Pattern HTTP_CLIENT = Pattern.compile(
            ".*(resttemplate|webclient|restclient|httpclient|feign|feignclient)$", Pattern.CASE_INSENSITIVE);

    // Имя, которое может означать и HTTP-клиент (paymentClient), и клиента-покупателя (client, ownerClient):
    // одного его мало, смотрим еще на то, что с объектом делают
    private static final Pattern MAYBE_CLIENT = Pattern.compile(".*client$", Pattern.CASE_INSENSITIVE);
    private static final Pattern GETTER = Pattern.compile("^(get|is)[A-Z].*");
    private static final Pattern SETTER = Pattern.compile("^set[A-Z].*");
    // client.isChildOfGroup(groupId), client.hasRole(role): проверка свойства клиента-покупателя, а не запрос
    private static final Pattern PREDICATE = Pattern.compile("^(is|has|can)[A-Z].*");

    // Методы Optional, стрима и любого объекта: по ним видно, что получатель - не HTTP-клиент
    private static final Set<String> CONTAINER_METHODS = Set.of(
            "map", "flatMap", "filter", "orElse", "orElseGet", "orElseThrow", "isPresent", "isEmpty", "ifPresent",
            "ifPresentOrElse", "stream", "equals", "hashCode", "toString");

    // Жизненный цикл и настройка клиента: сетевого запроса за ними нет
    private static final Set<String> NOT_REQUEST_METHODS = Set.of(
            "close", "shutdown", "shutdownNow", "destroy", "stop", "dispose", "connectionPool", "dispatcher",
            "newBuilder", "mutate", "builder", "getConnectionManager", "closeExpiredConnections",
            "closeIdleConnections", "evictAll");

    private static final Set<String> NETTY_CONFIGURATION = Set.of(
            "runOn", "responseTimeout", "option", "secure", "wiretap", "compress", "protocol", "keepAlive",
            "followRedirect", "baseUrl", "headers", "metrics", "proxy", "noProxy", "port", "resolver",
            "proxyWithSystemProperties", "httpResponseDecoder", "doOnRequest", "doOnResponse", "doOnConnected");

    private static final String EXCHANGE = "exchange";
    private static final int MIN_EXCHANGE_ARGUMENTS = 2;
    private static final Set<String> HTTP_METHODS = Set.of(
            "getForObject", "getForEntity", "postForObject", "postForEntity", "postForLocation", "patchForObject",
            "exchange", "retrieve", "openConnection", "openStream");

    /**
     * @return описание вызова (restTemplate.postForObject), если узел - HTTP-вызов
     */
    public Optional<String> describe(Node node) {
        return describe(node, true);
    }

    /**
     * То же, но без догадки по имени вида paymentClient: только известные клиенты (по типу, по имени restTemplate,
     * webClient, httpClient, feign) и HTTP-методы. ChatClient или Kafka-клиент по одному имени сюда не попадут
     */
    public Optional<String> describeKnownClient(Node node) {
        return describe(node, false);
    }

    /**
     * @return описание ссылки (restTemplate::getForObject, priceClient::fetch), если она указывает на метод
     * HTTP-клиента: известного по типу либо описанного интерфейсом Feign / Spring HTTP Interface
     */
    public Optional<String> describeReference(MethodReferenceExpr reference, ProjectClasses classes) {
        Optional<String> type = MethodReferences.scopeType(reference);
        boolean known = type.filter(HTTP_CLIENT_TYPES::contains).isPresent()
                && HTTP_METHODS.contains(reference.getIdentifier());
        boolean declarative = MethodReferences.ownerOf(reference, classes)
                .filter(owner -> HttpEndpoints.matches(reference, owner)).isPresent();
        return known || declarative ? Optional.of(Nodes.referenceLabel(reference)) : Optional.empty();
    }

    private Optional<String> describe(Node node, boolean guessByClientName) {
        if (!(node instanceof MethodCallExpr call)) {
            return Optional.empty();
        }
        if (call.getScope().isEmpty() || call.getScope().get().isThisExpr()) {
            return HttpEndpoints.implicit(call) ? Optional.of("this." + call.getNameAsString()) : Optional.empty();
        }

        Expression scope = call.getScope().get();
        String receiver = MethodCalls.receiverName(scope);
        return isHttpClient(call, scope, receiver, guessByClientName)
                ? Optional.of(receiver + "." + call.getNameAsString())
                : Optional.empty();
    }

    private boolean isHttpClient(MethodCallExpr call, Expression scope, String receiver, boolean guessByClientName) {
        String method = call.getNameAsString();
        // client.close(), httpClient.connectionPool(): закрытие и настройка клиента - не запрос;
        // getClass().getResource("x").openStream(): файл из своих ресурсов, а не обращение по сети
        if (NOT_REQUEST_METHODS.contains(method) || preparation(scope, method)
                || UrlOrigins.opensUrl(call) && UrlOrigins.protocol(scope) == UrlOrigins.Protocol.LOCAL) {
            return false;
        }
        if (method.equals("send") && jettyRequest(scope)) {
            return call.getArguments().isEmpty();
        }
        if (Types.isKindOf(scope, URL_TYPES).orElse(false)) {
            return HTTP_METHODS.contains(method);
        }
        // Тип из JDK, не связанный с сетью (Exchanger.exchange(), Map client), под имена подходит случайно
        // Если решатель тип не нашел, а объявлено поле RestTemplate restTemplate - судим по объявлению
        Optional<Boolean> byType = Types.matches(scope, HTTP_CLIENT_TYPES::contains)
                .or(() -> LocalTypes.findDeclaration(scope)
                        .flatMap(LocalTypes::declaredType)
                        .filter(HTTP_CLIENT_TYPES::contains)
                        .map(type -> true));
        // restTemplate.getMessageConverters(), restTemplate.setErrorHandler(...) - настройка клиента, а не запрос
        if (byType.isPresent()) {
            return byType.get() && !isAccessor(call);
        }

        // Свой класс проекта: сущность Client, модель ClientModel, обертка над RestTemplate. По имени о нем
        // не судим: настоящий HTTP-вызов внутри его методов найдется при обходе цепочки вызовов
        Optional<TypeDeclaration<?>> projectType = Types.projectType(scope);
        if (projectType.isEmpty() && (scope.isNameExpr() || scope.isFieldAccessExpr())) {
            projectType = LibraryTypes.declared(scope).flatMap(type -> type.toClassOrInterfaceType())
                    .flatMap(type -> ProjectDeclarations.of(type).find(type.getNameWithScope(), type));
        }
        if (projectType.isPresent()) {
            return HttpEndpoints.matches(call, projectType.get());
        }

        // request.exchange() у ServerRequest и ServerWebExchange отдает сам обмен, а не выполняет запрос: у
        // RestTemplate.exchange аргументов не меньше двух
        boolean byMethod = HTTP_METHODS.contains(method)
                && !(EXCHANGE.equals(method) && call.getArguments().size() < MIN_EXCHANGE_ARGUMENTS);
        return byMethod || isClientByName(call, scope, receiver, guessByClientName);
    }

    public static boolean preparation(Expression scope, String method) {
        if (NETTY_CONFIGURATION.contains(method) && reactorClient(scope)) {
            return true;
        }
        if (method.equals("start")) {
            return LibraryTypes.isType(scope, "org.eclipse.jetty.client.HttpClient")
                    || LibraryTypes.isType(scope, "org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient")
                    || LibraryTypes.isType(scope, "org.apache.http.impl.nio.client.CloseableHttpAsyncClient");
        }
        // Jetty GET сразу отдаёт ответ, а POST и newRequest создают изменяемый Request.
        return (method.equals("newRequest") || method.equals("POST"))
                && LibraryTypes.isType(scope, "org.eclipse.jetty.client.HttpClient");
    }

    public static boolean reactorClient(Expression value) {
        Expression current = value;
        for (int step = 0; step < 16 && current instanceof MethodCallExpr call && call.getScope().isPresent(); step++) {
            if (call.getNameAsString().equals("create") && LibrarySymbols.qualified(call, "reactor.netty.http.client.HttpClient")) {
                return true;
            }
            current = Nodes.unwrap(call.getScope().get());
        }
        return LibraryTypes.isType(current, "reactor.netty.http.client.HttpClient");
    }

    public static boolean jettyRequest(Expression value) {
        Expression receiver = Nodes.unwrap(value);
        if (LibraryTypes.isType(receiver, "org.eclipse.jetty.client.Request")
                || LibraryTypes.isType(receiver, "org.eclipse.jetty.client.api.Request")) {
            return true;
        }
        for (int step = 0; step < 16 && receiver instanceof MethodCallExpr call && call.getScope().isPresent(); step++) {
            receiver = Nodes.unwrap(call.getScope().get());
            if (call.getNameAsString().equals("newRequest") || call.getNameAsString().equals("POST")) {
                return LibraryTypes.isType(receiver, "org.eclipse.jetty.client.HttpClient");
            }
        }
        return false;
    }

    // Тип неизвестен: судим по имени получателя - apiClient, paymentGateway
    private boolean isClientByName(MethodCallExpr call, Expression scope, String receiver, boolean guessByClientName) {
        Expression value = Nodes.unwrap(scope);
        // HttpClientDefinition.lookup(...): статический метод класса, а не запрос через объект-клиент
        boolean onType = value.isNameExpr() && Character.isUpperCase(receiver.charAt(0));
        if (onType || isContainerCall(call, value)) {
            return false;
        }
        // restTemplate.getMessageConverters().remove(converter): работа с настройками клиента, а не запрос
        boolean onAccessorResult = value.isMethodCallExpr() && isAccessor(value.asMethodCallExpr());
        return HTTP_CLIENT.matcher(receiver).matches() && !onAccessorResult
                || guessByClientName && MAYBE_CLIENT.matcher(receiver).matches() && !isDataAccess(call, scope);
    }

    // describeClient(expression).map(...): получатель - результат вызова с аргументами, то есть то, что метод
    // вернул, а не объект-клиент; map, filter, orElse - методы Optional и стрима, у клиента их нет
    private boolean isContainerCall(MethodCallExpr call, Expression receiver) {
        return receiver.isMethodCallExpr() && !receiver.asMethodCallExpr().getArguments().isEmpty()
                || CONTAINER_METHODS.contains(call.getNameAsString());
    }

    // client.getChatId(), order.getClient().getId(), entity.setClient(client).setActive(true):
    // чтение и запись свойств объекта с данными, а не обращение по сети
    private boolean isDataAccess(MethodCallExpr call, Expression scope) {
        if (isAccessor(call) || PREDICATE.matcher(call.getNameAsString()).matches()) {
            return true;
        }
        Expression value = Nodes.unwrap(scope);
        return value.isMethodCallExpr() && isAccessor(value.asMethodCallExpr());
    }

    private boolean isAccessor(MethodCallExpr call) {
        String name = call.getNameAsString();
        return GETTER.matcher(name).matches() && call.getArguments().isEmpty()
                || SETTER.matcher(name).matches() && call.getArguments().size() == 1;
    }
}
