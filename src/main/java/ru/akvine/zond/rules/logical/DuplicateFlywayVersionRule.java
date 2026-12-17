package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.FlywayVersion;
import ru.akvine.zond.rules.files.SqlDialects;
import ru.akvine.zond.rules.files.TextFiles;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class DuplicateFlywayVersionRule extends AbstractContextRule {
    public record Migration(Path directory, String dialect, FlywayVersion version) {
    }

    @Override
    public String code() {
        return RuleCodes.DUPLICATE_FLYWAY_VERSION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторяющиеся версии SQL-миграций Flyway в одном каталоге с учётом числовых частей версии";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        Map<Migration, Path> first = new HashMap<>();
        for (TextFile file : context.textFiles()) {
            Optional<FlywayVersion> version = FlywayVersion.of(file);
            Path path = file.path();
            if (version.isEmpty() || !TextFiles.isMigration(file) || TestPaths.isTest(path)
                    || !FlywayVersion.inMigrationDirectory(path)) {
                continue;
            }
            // PostgreSQL и MySQL могут иметь отдельные наборы миграций одного модуля.
            Migration migration = new Migration(path.getParent(), SqlDialects.of(path.getFileName()).orElse(""),
                    version.get());
            Path previous = first.putIfAbsent(migration, path);
            if (previous != null && !previous.equals(path)) {
                violations.add(violation(path, "Версия Flyway " + migration.version() + " уже занята файлом '"
                        + previous.getFileName() + "'. Если обе миграции входят в один набор, Flyway остановится. "
                        + "Назначьте новой миграции свободную версию"));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
