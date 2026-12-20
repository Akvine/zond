package ru.akvine.zond.services;

import com.github.javaparser.ast.body.TypeDeclaration;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.ProjectUsages;

/**
 * Находки в коде, который не выполняется: класс нигде не используется либо бин никто не вызывает. Ошибка поведения
 * в таком классе проявиться не может, пока его не начнут вызывать, поэтому она остается подозрением: главное
 * сообщение о классе - что он не нужен - дает jr:206. Секреты и замечания о качестве кода сюда не относятся:
 * пароль в неиспользуемом классе лежит в хранилище так же, как в используемом
 */
@UtilityClass
class DeadCode {
    private static final Set<ErrorType> BEHAVIOUR = EnumSet.of(
            ErrorType.LOGICAL,
            ErrorType.CONCURRENCY,
            ErrorType.PERFORMANCE,
            ErrorType.RESOURCE,
            ErrorType.EXCEPTION,
            ErrorType.STREAM,
            ErrorType.DATE_AND_TIME);
    // По одному файлу не понять, пользуются ли его классами остальные
    private static final int MIN_FILES = 2;

    /**
     * Строки класса, который не используется
     */
    public record Range(String type, int begin, int end) {}

    /**
     * @param parts независимые части проверяемой папки: используется ли класс, решается внутри его части
     * @return те же находки; у ошибок поведения в неиспользуемых классах уверенность снижена до подозрения
     */
    public List<Violation> demote(List<Violation> violations, List<ScanContext> parts) {
        Set<Path> candidates = violations.stream()
                .filter(DeadCode::eligible)
                .map(Violation::file)
                .collect(Collectors.toSet());
        Map<Path, List<Range>> dead = new HashMap<>();
        for (ScanContext part : parts) {
            if (part.sources().size() < MIN_FILES
                    || part.sources().stream().noneMatch(source -> candidates.contains(source.path()))) {
                continue;
            }
            ProjectUsages usages = ProjectUsages.of(part.sources());
            for (SourceFile source : part.sources()) {
                if (!candidates.contains(source.path())) {
                    continue;
                }
                for (TypeDeclaration<?> type : source.nodesOf(TypeDeclaration.class)) {
                    boolean unused = (usages.isTypeDead(type) || usages.isUsedOnlyByTests(type))
                            && !usages.isModuleApi(type) || usages.isIdleBean(type);
                    if (unused && type.getRange().isPresent()) {
                        int begin = type.getRange().get().begin.line;
                        int end = type.getRange().get().end.line;
                        dead.computeIfAbsent(source.path(), path -> new ArrayList<>())
                                .add(new Range(type.getNameAsString(), begin, end));
                    }
                }
            }
        }
        return violations.stream().map(violation -> demote(violation, dead)).toList();
    }

    private Violation demote(Violation violation, Map<Path, List<Range>> dead) {
        if (!eligible(violation)) {
            return violation;
        }
        for (Range range : dead.getOrDefault(violation.file(), List.of())) {
            if (violation.line() >= range.begin() && violation.line() <= range.end()) {
                return new Violation(
                        violation.errorLevel(),
                        violation.errorType(),
                        violation.ruleCode(),
                        violation.ruleName(),
                        violation.file(),
                        violation.line(),
                        violation.message() + " [В приложении не найден путь к классу '" + range.type()
                                + "'. Проверьте точки входа и внешние вызовы с учётом правила jr:206.]",
                        Confidence.SUSPICION,
                        violation.steps(),
                        violation.evidence());
            }
        }
        return violation;
    }

    public boolean eligible(Violation violation) {
        return BEHAVIOUR.contains(violation.errorType())
                && violation.confidenceOrDefault().isAtLeast(Confidence.PROBABLE);
    }
}
