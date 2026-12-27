package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.ComposeFiles;
import ru.akvine.zond.rules.support.deployment.LaunchWords.Word;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** Привязывает build к одному из уже загруженных Dockerfile. Чтения с диска и подстановок из окружения нет. */
public record ComposeBuild(DockerBuild build, DockerBuild.Image image, boolean finalStage) {
    public static ComposeBuild find(TextFile file, YamlNode service, Map<Path, DockerBuild> builds) {
        YamlNode build = service.get("build");
        if (!build.exists() || build.get("dockerfile_inline").exists() || builds.isEmpty()) {
            return null;
        }
        String context = build.isScalar() ? build.text() : build.get("context").text();
        String path = build.get("dockerfile").text();
        if (context.contains("$") || context.contains("://") || path.contains("$")) {
            return null;
        }
        try {
            Path root = file.path().toAbsolutePath().normalize().getParent().resolve(context);
            DockerBuild found = builds.get(root.resolve(path.isBlank() ? "Dockerfile" : path).normalize());
            if (found == null) {
                return null;
            }
            DockerBuild effective = found.withArguments(arguments(build.get("args")));
            DockerBuild.Image selected = effective.target(build.get("target").text());
            return selected == null ? null : new ComposeBuild(found, selected, selected == effective.target(""));
        } catch (InvalidPathException invalid) {
            return null;
        }
    }

    private static Map<String, String> arguments(YamlNode args) {
        Map<String, String> values = new HashMap<>();
        args.entries().forEach((name, value) -> values.put(name,
                value.scalarType() == YamlNode.ScalarType.NULL ? "$?" : value.text()));
        for (YamlNode node : args.items()) {
            String definition = node.text();
            int pos = definition.indexOf('=');
            if (pos > 0) {
                values.put(definition.substring(0, pos), definition.substring(pos + 1));
            } else {
                values.put(definition, "$?");
            }
        }
        return values;
    }

    public static Map<String, Word> environment(YamlNode service) {
        Map<String, Word> values = new HashMap<>();
        ComposeFiles.environment(service).forEach((key, node) -> {
            String value = node.scalarType() == YamlNode.ScalarType.NULL
                    ? "$?" : ComposeFiles.valueOf(key, node);
            values.put(key, new Word(ContainerCommand.interpolate(value, false), node.line()));
        });
        for (YamlNode node : service.get("environment").items()) {
            if (node.isScalar() && !node.text().contains("=")) {
                values.put(node.text(), new Word("$?", node.line()));
            }
        }
        return values;
    }
}
