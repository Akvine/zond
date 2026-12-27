package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.deployment.LaunchWords.Word;

import java.util.HashMap;
import java.util.Map;

/** В Compose command заменяет CMD образа. В Kubernetes command заменяет ENTRYPOINT, а args заменяет CMD. */
public record ContainerPlan(TextFile source, TextFile optionsFile, String origin, JavaStartup java,
                            boolean inferred, boolean uncertainExit, int forwardedOptions) {
    public static ContainerPlan image(DockerBuild build) {
        DockerBuild.Image image = build.target("");
        ContainerCommand start = image.launch();
        JavaStartup java = JavaStartup.resolve(start, image.variables().environment(), false);
        return new ContainerPlan(build.file(), build.file(), image.entry().present() ? "ENTRYPOINT" : "CMD",
                java, false, false, image.variables().forwardedOptions());
    }

    public static ContainerPlan deployment(TextFile file, YamlNode service, ComposeBuild build, boolean kube,
                                           boolean inferred) {
        DockerBuild.Image image = build == null ? null : build.image();
        YamlNode executable = service.get(kube ? "command" : "entrypoint");
        YamlNode arguments = service.get(kube ? "args" : "command");
        boolean entrySet = defined(executable, kube);
        boolean argsSet = defined(arguments, kube);
        ContainerCommand entry = entrySet || image == null
                ? ContainerCommand.of(executable, kube) : image.entry();
        ContainerCommand args = argsSet || image == null || entrySet
                ? ContainerCommand.of(arguments, kube) : image.command();
        boolean inherited = image != null && !entrySet && (entry.present() || !argsSet);
        boolean external = kube ? service.get("envFrom").exists() : service.get("env_file").exists();
        Map<String, Word> own = kube ? kubeEnvironment(service) : ComposeBuild.environment(service);
        Map<String, Word> variables = new HashMap<>();
        boolean inheritedOptions = image != null && !own.containsKey("JAVA_OPTS");
        if (image != null) {
            variables.putAll(image.variables().environment());
        }
        variables.putAll(own);
        JavaStartup java = JavaStartup.resolve(entry.append(args), variables, kube);
        String keyword = inherited ? entry.present() ? "ENTRYPOINT" : "CMD"
                : kube ? "command" : entry.present() ? "entrypoint" : "command";
        // Имя процесса может быть взято из Dockerfile, а ошибочный аргумент — из манифеста.
        boolean argumentInManifest = argsSet && java.literalIndex() > 0 && !java.process().shell()
                && java.literalIndex() >= entry.words().size();
        return new ContainerPlan(inherited && !argumentInManifest ? build.build().file() : file,
                inheritedOptions ? build.build().file() : file, keyword, java, inferred, external,
                inheritedOptions ? image.variables().forwardedOptions() : 0);
    }

    public static boolean defined(YamlNode node, boolean kube) {
        return kube ? !node.items().isEmpty() : node.exists() && node.scalarType() != YamlNode.ScalarType.NULL;
    }

    public static Map<String, Word> kubeEnvironment(YamlNode service) {
        Map<String, Word> values = new HashMap<>();
        for (YamlNode env : service.get("env").items()) {
            String text = env.get("valueFrom").exists() ? "$?" : env.get("value").text();
            values.put(env.get("name").text(), new Word(text, env.line()));
        }
        return values;
    }

    public String optionsMessage() {
        return "Команда запуска '" + origin + " " + java.command().summary() + "' в "
                + source.path().getFileName() + ":" + java.command().line()
                + " не подставляет JAVA_OPTS. JVM сама эту переменную не читает."
                + " Для параметров JVM рассмотрите JAVA_TOOL_OPTIONS.";
    }

    public ContainerPlan forOneShotTask() {
        return new ContainerPlan(source, optionsFile, origin, java, inferred, true, forwardedOptions);
    }

    public boolean missingExitUncertain() {
        return uncertainExit || inferred || java.jvm().unresolved();
    }
}
