package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.rules.files.Dockerfiles.Instruction;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.LaunchWords.Word;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** jaotc относился к конкретному JDK в этапе RUN. Версия JVM в итоговом образе здесь не определяет результат. */
public final class AotCompiler {
    private static final Set<String> COMMANDS = Set.of("jaotc", "$JAVA_HOME/bin/jaotc",
            "${JAVA_HOME}/bin/jaotc", "/opt/java/openjdk/bin/jaotc");
    private static final List<String> SHELL = List.of("/bin/sh", "-c");

    private AotCompiler() {
    }

    public static void inspect(Review scan) {
        for (DockerBuild build : DockerBuild.of(scan.context()).values()) {
            stages(scan, build);
        }
    }

    private static void stages(Review scan, DockerBuild build) {
        Map<Integer, DockerBuild.Image> images = new HashMap<>();
        for (DockerBuild.Image image : build.images()) {
            images.put(image.stage().line(), image);
        }
        int jdk = 0;
        for (Instruction instruction : build.instructions()) {
            if (instruction.keyword().equals("FROM")) {
                DockerBuild.Image image = images.get(instruction.line());
                jdk = image == null ? 0 : JavaRuntimeImage.version(image.base()).orElse(0);
            } else if (jdk >= 17 && instruction.keyword().equals("RUN") && invokesCompiler(instruction)) {
                scan.report(build.file().path(), instruction.line(), "В этом этапе выбран JDK " + jdk
                        + ". Из стандартного JDK 17 удалили jaotc. Пересмотрите шаг AOT-компиляции.");
            } else if ((instruction.keyword().equals("COPY") || instruction.keyword().equals("ADD"))
                    && instruction.arguments().contains("jaotc")
                    || instruction.keyword().equals("ENV") && instruction.arguments().contains("JAVA_HOME")) {
                jdk = 0;
            }
        }
    }

    private static boolean invokesCompiler(Instruction run) {
        ContainerCommand command = ContainerCommand.docker(run, SHELL);
        List<Word> words = LaunchWords.command(command.words(), Map.of(), false);
        return !words.isEmpty() && COMMANDS.contains(words.getFirst().text());
    }
}
