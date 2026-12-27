package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Проверки идут по узлам создания обработчиков. Наличие другого бина в проекте ничего не говорит об их настройках. */
public final class KafkaRecovery {
    public enum Kind {
        UNBOUNDED, SOURCE, MISSING
    }

    private static final String KAFKA = "org.springframework.kafka.listener.";
    private static final String DLT = "DeadLetterPublishingRecoverer";
    private static final Set<String> HANDLERS = Set.of(
            "DefaultErrorHandler", "SeekToCurrentErrorHandler", "DefaultAfterRollbackProcessor", "RecoveringBatchErrorHandler");
    private static final PerSources<KafkaRecovery> CACHE = new PerSources<>();
    private final Map<Kind, List<ObjectCreationExpr>> findings = new EnumMap<>(Kind.class);

    private KafkaRecovery(Review scan) {
        for (SourceFile file : scan.context().sources()) {
            for (ObjectCreationExpr creation : file.nodesOf(ObjectCreationExpr.class)) {
                String type = creation.getType().getNameAsString();
                if ((!HANDLERS.contains(type) && !DLT.equals(type)) || creation.getArguments().isEmpty()
                        || !LibraryTypes.isType(creation.getType(), KAFKA + type)
                        || creation.getAnonymousClassBody().isPresent() || TestClasses.isInside(creation)
                        || creation.findAncestor(MethodDeclaration.class)
                        .filter(method -> ConstantValues.isUnreachable(creation, method)).isPresent()) {
                    continue;
                }
                if (DLT.equals(type)) {
                    switch (KafkaDestination.resolve(scan, creation)) {
                        case SOURCE_TOPIC -> add(Kind.SOURCE, creation);
                        case NO_TOPIC -> add(Kind.MISSING, creation);
                        case OTHER -> { }
                    }
                } else if (KafkaBackOff.unbounded(scan, creation)) {
                    add(Kind.UNBOUNDED, creation);
                }
            }
        }
    }

    private void add(Kind kind, ObjectCreationExpr site) {
        findings.computeIfAbsent(kind, key -> new ArrayList<>()).add(site);
    }

    public static void inspect(Review scan, Kind kind) {
        KafkaRecovery analysis = CACHE.get(scan.context().sources(), sources -> new KafkaRecovery(scan));
        String message = switch (kind) {
            case UNBOUNDED -> "У повторяемой ошибки нет явного предела BackOff. Если запись неисправима, "
                    + "обработка партиции может остановиться до вызова recoverer. Проверьте лимиты и стратегию отказа";
            case SOURCE -> "Функция возвращает исходный topic() даже при смене партиции. "
                    + "При повторном чтении этой же группой нужен явный предел либо отдельный топик ошибок";
            case MISSING -> "Маршрут не выбирает ни одного топика. В зависимости от версии и настроек "
                    + "возможен отказ отправки или пропуск записи. Проверьте отдельный путь для исключённых записей";
        };
        for (ObjectCreationExpr creation : analysis.findings.getOrDefault(kind, List.of())) {
            scan.reportAt(creation, message);
        }
    }
}
