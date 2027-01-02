package ru.akvine.zond.rules.support.privacy;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.ResourceLines;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.PropertyLines;
import ru.akvine.zond.rules.support.privacy.SensitiveFindings.Finding;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public record PrivateDataIndex(List<Finding> findings) {
    private static final long MAX_TREE_BYTES = 2L * 1024 * 1024;
    private static final long MAX_FILE_BYTES = 32L * 1024 * 1024;
    private static final Set<TextFileType> SPECIALIZED = Set.of(TextFileType.GITHUB_WORKFLOW,
            TextFileType.GITLAB_CI, TextFileType.KUBERNETES, TextFileType.HELM_VALUES, TextFileType.COMPOSE,
            TextFileType.OPENAPI, TextFileType.DOCKERFILE, TextFileType.MESSAGES);

    public PrivateDataIndex {
        findings = List.copyOf(findings);
    }

    public static PrivateDataIndex of(ScanContext context) {
        return context.indexes().module(PrivateDataIndex.class, () -> build(context));
    }

    public static PrivateDataIndex build(ScanContext context) {
        List<Finding> result = new ArrayList<>();
        RedactionDictionary redactions = RedactionDictionary.of(context);
        JavaPrivateData.collect(context, redactions, result);
        for (ConfigFile file : context.configFiles()) {
            SensitiveFindings found = new SensitiveFindings(file.path(), redactions);
            for (ConfigProperty property : file.properties()) {
                // Прямые значения секретных настроек разбирает jr:204.
                found.value(property.line(), property.key(), property.value(), false, file.isNonProduction(property));
            }
            comments(file.comments(), found);
            found.collect(result);
        }
        ConvertedColumns columns = null;
        for (TextFile file : context.textFiles()) {
            SensitiveFindings found = new SensitiveFindings(file.path(), redactions);
            if (file.type() == TextFileType.SENSITIVE_RESOURCE) {
                readAdditional(file.path(), found);
            } else if (file.type() == TextFileType.SQL || file.type() == TextFileType.CQL) {
                if (columns == null) {
                    columns = new ConvertedColumns(context.sources());
                }
                new PrivateSqlLiterals(found, columns).read(file.lines());
            } else {
                read(file.name().toLowerCase(Locale.ROOT), file.lines(), found, !SPECIALIZED.contains(file.type()));
            }
            found.collect(result);
        }
        return new PrivateDataIndex(result);
    }

    public static void readAdditional(Path file, SensitiveFindings found) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            long size = Files.size(file);
            if (size > MAX_FILE_BYTES) {
                return;
            }
            if (name.endsWith(".json") || name.endsWith(".ndjson") || name.endsWith(".jsonl")) {
                try (BufferedReader input = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    if (new StructuredPrivateData(found).json(input, true)) {
                        return;
                    }
                }
            }
            if (size <= MAX_TREE_BYTES && (name.endsWith(".xml") || name.endsWith(".properties")
                    || name.endsWith(".yml") || name.endsWith(".yaml"))) {
                read(name, ResourceLines.read(file), found, true);
                return;
            }
            PrivateDataLines lines = new PrivateDataLines(found, name, true);
            try (BufferedReader input = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                int number = 0;
                String line;
                while ((line = input.readLine()) != null) {
                    lines.accept(++number, line);
                }
                lines.finish();
            }
        } catch (IOException failure) {
            System.err.println("Не удалось прочитать дополнительный файл настроек или данных "
                    + PrivateText.mask(file.toString()));
        }
    }

    public static void read(String name, List<String> lines, SensitiveFindings found, boolean settings) {
        if (name.endsWith(".properties") || name.endsWith(".yaml") || name.endsWith(".yml")) {
            comments(FileSystemConfigLoader.comments(lines, !name.endsWith(".properties")), found);
        }
        if (name.endsWith(".properties")) {
            for (ConfigProperty property : PropertyLines.parse(lines, new ArrayList<>())) {
                found.value(property.line(), property.key(), property.value(), settings, false);
            }
            return;
        }
        StructuredPrivateData structured = new StructuredPrivateData(found);
        if (name.endsWith(".json") && structured.json(new StringReader(String.join("\n", lines)), settings)) {
            return;
        }
        if (name.endsWith(".xml") && structured.xml(lines, settings)) {
            return;
        }
        if ((name.endsWith(".yaml") || name.endsWith(".yml")) && structured.yaml(lines, settings)) {
            return;
        }
        new PrivateDataLines(found, name, settings).read(lines);
    }

    public static void comments(List<ConfigFile.Comment> comments, SensitiveFindings found) {
        for (ConfigFile.Comment comment : comments) {
            found.content(comment.line(), comment.content(), true, true);
        }
    }
}
