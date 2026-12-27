package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.Dockerfiles;
import ru.akvine.zond.rules.files.Dockerfiles.Instruction;
import ru.akvine.zond.rules.files.Dockerfiles.Stage;
import ru.akvine.zond.rules.files.TextFiles;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Снимок конфигурации каждого FROM, доступный по имени для build.target. Копирование файлов его не наследует. */
public final class DockerBuild {
    private static final List<String> DEFAULT_SHELL = List.of("/bin/sh", "-c");
    private static final int MAX_STAGES = 2_048;
    private final TextFile file;
    private final List<Instruction> instructions;
    private final List<Image> images = new ArrayList<>();
    private final Map<String, Image> named = new HashMap<>();
    private final DockerVariables global = new DockerVariables();

    private DockerBuild(TextFile file, List<Instruction> instructions, Map<String, String> supplied) {
        this.file = file;
        this.instructions = instructions;
        Map<Integer, Stage> stages = new HashMap<>();
        for (Stage stage : Dockerfiles.stages(instructions)) {
            stages.put(stage.line(), stage);
        }
        if (stages.size() > MAX_STAGES) {
            return;
        }
        Image active = null;
        for (Instruction next : instructions) {
            switch (next.keyword()) {
                case "ARG" -> {
                    DockerVariables variables = active == null ? global : active.variables;
                    variables.declare(next, global, supplied);
                }
                case "FROM" -> {
                    Stage stage = stages.get(next.line());
                    if (stage == null) {
                        images.clear();
                        named.clear();
                        return;
                    }
                    String image = global.expand(stage.image());
                    Image parent = named.get(image.toLowerCase(Locale.ROOT));
                    active = new Image(stage, parent, image, resets(next));
                    images.add(active);
                    if (!stage.alias().isEmpty()) {
                        named.put(stage.alias(), active);
                    }
                }
                default -> {
                    if (active != null) {
                        active.apply(next);
                    }
                }
            }
        }
    }

    public static Map<Path, DockerBuild> of(ScanContext context) {
        return context.indexes().module(Index.class, () -> new Index(context)).builds;
    }

    public DockerBuild withArguments(Map<String, String> supplied) {
        return supplied.isEmpty() ? this : new DockerBuild(file, instructions, supplied);
    }

    public TextFile file() {
        return file;
    }

    public List<Instruction> instructions() {
        return instructions;
    }

    public List<Image> images() {
        return List.copyOf(images);
    }

    public DockerVariables global() {
        return global;
    }

    public Image target(String name) {
        if (!name.isBlank()) {
            return named.get(name.toLowerCase(Locale.ROOT));
        }
        return images.isEmpty() ? null : images.getLast();
    }

    private Set<String> resets(Instruction from) {
        Set<String> fields = new HashSet<>();
        for (String token : from.arguments().split("\\s+")) {
            if (!token.startsWith("--")) {
                break;
            }
            if (token.startsWith("--reset=")) {
                fields.addAll(List.of(token.substring(8).toLowerCase(Locale.ROOT).split(",")));
            }
        }
        return fields;
    }

    public static final class Index {
        private final Map<Path, DockerBuild> builds;

        private Index(ScanContext context) {
            Map<Path, DockerBuild> all = new LinkedHashMap<>();
            for (TextFile file : context.textFiles()) {
                if (TextFiles.isDockerfile(file)) {
                    all.put(file.path().toAbsolutePath().normalize(),
                            new DockerBuild(file, Dockerfiles.instructions(file), Map.of()));
                }
            }
            builds = java.util.Collections.unmodifiableMap(all);
        }
    }

    public static final class Image {
        private final Stage stage;
        private final Image parent;
        private final String base;
        private final int baseLine;
        private final boolean variable;
        private final DockerVariables variables;
        private ContainerCommand entry;
        private ContainerCommand command;
        private List<String> shell;
        private boolean localCommand;
        private boolean healthDisabled;

        private Image(Stage stage, Image parent, String image, Set<String> reset) {
            this.stage = stage;
            this.parent = parent;
            base = parent == null ? image : parent.base;
            baseLine = parent == null ? stage.line() : parent.baseLine;
            variable = stage.image().contains("$") || parent != null && parent.variable;
            variables = parent == null ? new DockerVariables() : new DockerVariables(parent.variables);
            if (reset.contains("env")) {
                variables.clearEnvironment();
            }
            healthDisabled = parent != null && !reset.contains("healthcheck") && parent.healthDisabled;
            shell = parent == null || reset.contains("shell") ? DEFAULT_SHELL : parent.shell;
            command = parent == null || reset.contains("cmd") ? ContainerCommand.empty() : parent.command;
            entry = parent == null || reset.contains("entrypoint") ? ContainerCommand.empty() : parent.entry;
        }

        private void apply(Instruction instruction) {
            switch (instruction.keyword()) {
                case "ENV" -> variables.assign(instruction);
                case "HEALTHCHECK" -> healthDisabled = instruction.arguments().equalsIgnoreCase("NONE");
                case "SHELL" -> shell = ContainerCommand.jsonArray(instruction.arguments()).orElse(List.of("?"));
                case "ENTRYPOINT" -> {
                    entry = ContainerCommand.docker(instruction, shell);
                    if (!localCommand) {
                        command = ContainerCommand.empty();
                    }
                }
                case "CMD" -> {
                    command = ContainerCommand.docker(instruction, shell);
                    localCommand = true;
                }
                default -> {
                    // Прочие инструкции не меняют команду запуска.
                }
            }
        }

        public Stage stage() {
            return stage;
        }

        public Image parent() {
            return parent;
        }

        public String base() {
            return base;
        }

        public int baseLine() {
            return baseLine;
        }

        public boolean healthDisabled() {
            return healthDisabled;
        }

        public boolean variable() {
            return variable;
        }

        public ContainerCommand entry() {
            return entry;
        }

        public ContainerCommand command() {
            return command;
        }

        public ContainerCommand launch() {
            return entry.append(command);
        }

        public DockerVariables variables() {
            return variables;
        }
    }
}
