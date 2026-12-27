package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.messaging.KafkaPublishing;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Обмен сообщениями через брокер: кто слушает очередь или топик и кто в них отправляет.
 * Общие признаки для правил о потере, повторе и порядке сообщений.
 */
public final class Messaging {
    private Messaging() {
    }

    private static final Set<String> RABBIT_LISTENERS = Set.of("RabbitListener", "RabbitHandler");
    private static final Set<String> KAFKA_LISTENERS = Set.of("KafkaListener", "KafkaHandler");
    private static final Set<String> OTHER_LISTENERS = Set.of("JmsListener", "SqsListener", "StreamListener");

    // Объект, через который подтверждают сообщение вручную
    private static final Set<String> ACKNOWLEDGMENT_TYPES = Set.of("Acknowledgment", "Channel");

    private static final Set<String> RABBIT_TEMPLATES = Set.of(
            "RabbitTemplate", "AmqpTemplate", "RabbitOperations", "RabbitMessagingTemplate", "AsyncRabbitTemplate");
    private static final Set<String> KAFKA_TEMPLATES = Set.of(
            "KafkaTemplate", "KafkaOperations", "ReplyingKafkaTemplate", "KafkaProducer");
    private static final Set<String> OTHER_TEMPLATES = Set.of(
            "JmsTemplate", "JmsMessagingTemplate", "StreamBridge", "SqsTemplate", "QueueMessagingTemplate");

    // Если тип определить не удалось, отправителя выдает имя: orderKafkaTemplate, rabbitTemplate
    private static final Pattern KAFKA_NAME = Pattern.compile(".*kafka(template|producer|operations).*", Pattern.CASE_INSENSITIVE);
    private static final Pattern TEMPLATE_NAME = Pattern.compile(
            ".*(rabbittemplate|amqptemplate|kafkatemplate|kafkaproducer|jmstemplate|streambridge|sqstemplate).*",
            Pattern.CASE_INSENSITIVE);

    private static final Set<String> SEND_METHODS = Set.of(
            "send", "sendDefault", "convertAndSend", "sendAndReceive", "convertSendAndReceive",
            "convertSendAndReceiveAsType");
    private static final Set<String> KAFKA_SEND_METHODS = Set.of("send", "sendDefault");

    private static final Set<String> BROAD_EXCEPTIONS = Set.of("Exception", "Throwable", "RuntimeException");

    /**
     * @return методы, которые получают сообщения из очереди или топика
     */
    public static List<MethodDeclaration> listeners(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodDeclaration.class).stream().filter(Messaging::isListener).toList();
    }

    public static boolean isListener(MethodDeclaration method) {
        return isRabbitListener(method) || isKafkaListener(method) || Annotations.hasAny(method, OTHER_LISTENERS);
    }

    public static boolean isRabbitListener(MethodDeclaration method) {
        return Annotations.hasAny(method, RABBIT_LISTENERS);
    }

    public static boolean isKafkaListener(MethodDeclaration method) {
        return KAFKA_LISTENERS.stream().anyMatch(name -> Annotations.find(method, name)
                .filter(annotation -> AnnotationOrigin.matches(annotation, "org.springframework.kafka.annotation"))
                .isPresent());
    }

    /**
     * @return параметр, через который слушатель подтверждает сообщение сам: Acknowledgment у Kafka, Channel у RabbitMQ
     */
    public static Optional<Parameter> acknowledgment(MethodDeclaration listener) {
        return listener.getParameters().stream()
                .filter(parameter -> ACKNOWLEDGMENT_TYPES.contains(typeName(parameter.getType())))
                .findFirst();
    }

    /**
     * @return описание отправки (kafkaTemplate.send), если вызов отдает сообщение брокеру
     */
    public static Optional<String> describeSend(MethodCallExpr call) {
        if (call.getScope().isEmpty() || !SEND_METHODS.contains(call.getNameAsString())) {
            return Optional.empty();
        }
        Expression scope = call.getScope().get();
        String receiver = MethodCalls.receiverName(scope);
        boolean isTemplate = isAnyOf(scope, RABBIT_TEMPLATES, receiver)
                || isKafkaSend(call)
                || isAnyOf(scope, OTHER_TEMPLATES, receiver);
        return isTemplate ? Optional.of(receiver + "." + call.getNameAsString()) : Optional.empty();
    }

    /**
     * @return true для kafkaTemplate.send(...): отправка в Kafka не ждет ответа брокера
     */
    public static boolean isKafkaSend(MethodCallExpr call) {
        if (call.getScope().isEmpty() || !KAFKA_SEND_METHODS.contains(call.getNameAsString())) {
            return false;
        }
        Expression scope = call.getScope().get();
        return (LocalTypes.isAnyOf(scope, KAFKA_TEMPLATES,
                () -> KAFKA_NAME.matcher(MethodCalls.receiverName(scope)).matches()) || KafkaPublishing.producer(scope))
                && KafkaPublishing.compatible(scope);
    }

    /**
     * @return true, если catch ловит все подряд: Exception, RuntimeException или Throwable
     */
    public static boolean catchesEverything(CatchClause clause) {
        Type type = clause.getParameter().getType();
        if (type.isUnionType()) {
            return type.asUnionType().getElements().stream().anyMatch(element -> BROAD_EXCEPTIONS.contains(typeName(element)));
        }
        return BROAD_EXCEPTIONS.contains(typeName(type));
    }

    /**
     * @return true, если из catch исключение уходит дальше: throw в самом catch либо вызов своего метода,
     * который всегда бросает исключение, - handleDataIntegrityIssues(command, dve) с throw в конце
     */
    public static boolean rethrows(CatchClause clause) {
        return !clause.getBody().findAll(ThrowStmt.class).isEmpty()
                || clause.getBody().getStatements().stream()
                .filter(statement -> statement.isExpressionStmt()
                        && statement.asExpressionStmt().getExpression().isMethodCallExpr())
                .map(statement -> statement.asExpressionStmt().getExpression().asMethodCallExpr())
                .anyMatch(call -> declarationOf(call).filter(Messaging::alwaysThrows).isPresent());
    }

    // Объявление вызванного метода проекта; вызов своего метода без объекта находится и без решателя типов
    private static Optional<MethodDeclaration> declarationOf(MethodCallExpr call) {
        Optional<MethodDeclaration> solved = Types.declaration(call);
        if (solved.isPresent() || call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()) {
            return solved;
        }
        Optional<ClassOrInterfaceDeclaration> owner = ownerOf(call);
        if (owner.isEmpty()) {
            return Optional.empty();
        }
        List<MethodDeclaration> candidates = owner.get().getMethodsByName(call.getNameAsString()).stream()
                .filter(method -> method.getParameters().size() == call.getArguments().size())
                .toList();
        return candidates.size() == 1 ? Optional.of(candidates.getFirst()) : Optional.empty();
    }

    // Последняя команда метода - throw, и выйти из него через return нельзя
    private static boolean alwaysThrows(MethodDeclaration method) {
        return method.getBody()
                .filter(body -> body.getStatements().getLast().filter(Statement::isThrowStmt).isPresent())
                .filter(body -> body.findAll(ReturnStmt.class).stream().allMatch(exit -> Nodes.isInNestedScope(exit, body)))
                .isPresent();
    }

    /**
     * @return true, если слушатель сам глушит любое исключение: весь его код стоит в try с catch (Exception),
     * из которого ничего не бросается. До брокера ошибка у такого слушателя не доходит
     */
    public static boolean swallowsEverything(MethodDeclaration listener) {
        if (listener.getBody().isEmpty()) {
            return false;
        }
        TryStmt guarded = null;
        for (Statement statement : listener.getBody().get().getStatements()) {
            if (statement.isEmptyStmt() || localBinding(statement) || logOnly(statement)) {
                continue;
            }
            if (guarded != null || !statement.isTryStmt()) {
                return false;
            }
            guarded = statement.asTryStmt();
        }
        return guarded != null && guarded.getCatchClauses().stream().anyMatch(Messaging::catchesEverything)
                && guarded.getCatchClauses().stream().noneMatch(Messaging::rethrows)
                && guarded.getFinallyBlock().filter(block -> block.findFirst(ThrowStmt.class).isPresent()
                || block.findFirst(MethodCallExpr.class).isPresent()).isEmpty();
    }

    private static boolean logOnly(Statement statement) {
        if (!statement.isExpressionStmt() || !(statement.asExpressionStmt().getExpression() instanceof MethodCallExpr call)
                || !Evidence.named(call, "trace", "debug", "info", "warn", "error")) {
            return false;
        }
        String owner = call.getScope().map(Object::toString).orElse("");
        if (!owner.equalsIgnoreCase("log") && !owner.equalsIgnoreCase("logger")) {
            return false;
        }
        return call.getArguments().stream().allMatch(argument ->
                argument.findAll(MethodCallExpr.class).stream().allMatch(read -> read.getArguments().isEmpty()
                        && (read.getNameAsString().startsWith("get") || read.getNameAsString().startsWith("is")
                        || Evidence.named(read, "name", "toString", "size"))));
    }

    private static boolean localBinding(Statement statement) {
        if (!statement.isExpressionStmt() || !statement.asExpressionStmt().getExpression().isVariableDeclarationExpr()) {
            return false;
        }
        return statement.asExpressionStmt().getExpression().asVariableDeclarationExpr().getVariables().stream()
                .allMatch(variable -> variable.getInitializer().map(Nodes::unwrap)
                        .map(value -> value.isLiteralExpr() || value.isNameExpr()).orElse(true));
    }

    /**
     * @return класс, в котором объявлен метод
     */
    public static Optional<ClassOrInterfaceDeclaration> ownerOf(Node node) {
        return node.findAncestor(ClassOrInterfaceDeclaration.class);
    }

    private static boolean isAnyOf(Expression scope, Set<String> types, String receiver) {
        return LocalTypes.isAnyOf(scope, types, () -> TEMPLATE_NAME.matcher(receiver).matches());
    }

    private static String typeName(Type type) {
        return LocalTypes.typeName(type);
    }
}
