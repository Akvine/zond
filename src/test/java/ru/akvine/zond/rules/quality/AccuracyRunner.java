package ru.akvine.zond.rules.quality;

import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.services.Scanner;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class AccuracyRunner {
    private final Scanner scanner;
    private final List<Rule> rules;
    private final AccuracyCorpus corpus;

    public AccuracyRunner(AccuracyCorpus corpus) throws ReflectiveOperationException {
        this.corpus = corpus;
        this.rules = corpus.rules();
        this.scanner = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), rules, (number, count, rule) -> {}, RuleSettings.empty());
    }

    public Map<String, Boolean> run() {
        ScanResult result = scanner.scanSnapshot(corpus.source(), ScanOptions.defaults().withThreads(2), this::verifyInputs);
        if (!result.failedFiles().isEmpty() || result.rulesCount() != rules.size() || result.insights().partial()) {
            throw new IllegalStateException("Неполный прогон выборки " + result.failedFiles() + " " + result.insights().summary());
        }
        return corpus.observed(result.violations());
    }

    public void verifyInputs(ScanContext context) {
        Set<Path> inputs = new HashSet<>();
        context.sources().forEach(file -> inputs.add(file.path().toAbsolutePath().normalize()));
        context.textFiles().forEach(file -> inputs.add(file.path().toAbsolutePath().normalize()));
        context.configFiles().forEach(file -> inputs.add(file.path().toAbsolutePath().normalize()));
        for (AccuracyCorpus.Case sample : corpus.cases()) {
            if (!inputs.contains(sample.file())) {
                throw new IllegalStateException("Файл разметки пропущен · " + sample.id());
            }
        }
    }
}
