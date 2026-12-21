package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Optional;

/** Какая часть данных действительно попадает в текст записи. */
public final class LogValues {
    private static final String AMQP_MESSAGE = "org.springframework.amqp.core.Message";
    private static final String MULTIPART_FILE = "org.springframework.web.multipart.MultipartFile";

    private LogValues() {
    }

    public static boolean omitted(MethodCallExpr log, int index, String type) {
        if (index == 0 || !Loggers.isSlf4j(log)) {
            return false;
        }
        // Последний Throwable может попасть в стек даже при отсутствии свободной подстановки.
        Expression argument = log.getArgument(index);
        if (!type.equals("String") && !contentType(argument)) {
            return false;
        }
        return StringLiterals.textOf(log.getArgument(0))
                .filter(message -> index > Loggers.placeholders(message)).isPresent();
    }

    private static boolean contentType(Expression value) {
        return value instanceof MethodCallExpr call && call.getNameAsString().equals("getContentType")
                && call.getArguments().isEmpty()
                && call.getScope().filter(scope -> LibraryTypes.isType(scope, MULTIPART_FILE)).isPresent();
    }

    public static boolean plainEnum(Expression value, String name) {
        Optional<TypeDeclaration<?>> type = Types.projectType(value)
                .or(() -> ProjectDeclarations.of(value).find(name, value));
        if (!(type.orElse(null) instanceof EnumDeclaration enumeration)
                || Annotations.has(enumeration, "ToString") || Annotations.has(enumeration, "Data")
                || enumeration.getMethodsByName("toString").stream().anyMatch(method -> method.getParameters().isEmpty())) {
            return false;
        }
        return enumeration.getEntries().stream().flatMap(entry -> entry.getClassBody().stream())
                .noneMatch(member -> member instanceof MethodDeclaration method
                        && method.getNameAsString().equals("toString") && method.getParameters().isEmpty());
    }

    public static boolean brokerQueue(Expression value) {
        Expression source = LocalTypes.stableLocal(value).flatMap(variable -> variable.getInitializer()).orElse(value);
        if (!(source instanceof MethodCallExpr name) || !name.getNameAsString().equals("getConsumerQueue")
                || !name.getArguments().isEmpty() || !(name.getScope().orElse(null) instanceof MethodCallExpr metadata)
                || !metadata.getNameAsString().equals("getMessageProperties") || !metadata.getArguments().isEmpty()
                || !(metadata.getScope().orElse(null) instanceof NameExpr message)
                || !(LocalTypes.findDeclaration(message).orElse(null) instanceof Parameter parameter)
                || !LibraryTypes.isType(parameter.getType(), AMQP_MESSAGE)) {
            return false;
        }
        // Входящий объект мог быть изменён программно. Не переносим вывод на заголовки и тело.
        return Nodes.enclosingCallable(message).filter(owner -> owner.findAll(MethodCallExpr.class).stream()
                .noneMatch(call -> call.getNameAsString().equals("setConsumerQueue")))
                .filter(owner -> ReachingDefinitions.of(owner).definitionsOf(message)
                        .filter(definitions -> definitions.size() == 1 && definitions.iterator().next() == parameter)
                        .isPresent()).isPresent();
    }
}
