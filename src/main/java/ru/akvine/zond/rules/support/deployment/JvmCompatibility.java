package ru.akvine.zond.rules.support.deployment;

import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.JvmLaunch.Option;
import ru.akvine.zond.rules.support.deployment.LaunchWords.Word;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Различает экспериментальные и удалённые флаги, учитывает порядок включения и отмены сборщиков мусора. */
public final class JvmCompatibility {
    private static final Set<String> AOT = Set.of("UseAOT", "PrintAOT", "AOTLibrary");
    private static final Set<String> COMMON_GC = Set.of("UseG1GC", "UseSerialGC", "UseParallelGC");
    private static final Set<String> MODERN_GC = Set.of("UseZGC", "UseShenandoahGC");
    private static final Set<String> REMOVED = Set.of("UseConcMarkSweepGC", "UseParNewGC", "AggressiveOpts",
            "TraceClassLoading", "TraceClassUnloading", "PermSize", "MaxPermSize");

    public enum Kind {
        REMOVED_FLAG, EXPERIMENTAL, COLLECTORS
    }

    public record Problem(Kind kind, Path file, int line, String message) {
    }

    public record Failure(Kind kind, Option option, String message) {
    }

    private JvmCompatibility() {
    }

    public static void inspect(Review scan, Kind kind) {
        for (Problem issue : ContainerDeployments.of(scan.context()).incompatible()) {
            if (issue.kind() == kind) {
                scan.report(issue.file(), issue.line(), issue.message());
            }
        }
    }

    public static Optional<Problem> image(DockerBuild build, JavaStartup java) {
        return validate(build.target("").base(), java)
                .map(issue -> locate(issue, build.file().path()));
    }

    public static Optional<Problem> deployment(TextFile file, YamlNode service, ComposeBuild link,
                                                boolean kube, JavaStartup java) {
        String base = link == null ? service.get("image").text() : link.image().base();
        return validate(base, java).map(issue -> {
            boolean inherited = link != null && fromImage(issue.option(), service, link.image(), kube, java);
            return locate(issue, inherited ? link.build().file().path() : file.path());
        });
    }

    private static boolean fromImage(Option option, YamlNode service, DockerBuild.Image image, boolean kube,
                                     JavaStartup java) {
        if (!option.source().equals("command")) {
            Map<String, Word> local = kube ? ContainerPlan.kubeEnvironment(service) : ComposeBuild.environment(service);
            return !local.containsKey(option.source()) && image.variables().environment().containsKey(option.source());
        }
        if (ContainerPlan.defined(service.get(kube ? "command" : "entrypoint"), kube)) {
            return false;
        }
        if (!ContainerPlan.defined(service.get(kube ? "args" : "command"), kube)) {
            return true;
        }
        int index = java.process().command().indexOf(option.flag());
        return image.entry().present() && (java.process().shell() || index >= 0 && index < image.entry().words().size());
    }

    private static Problem locate(Failure issue, Path path) {
        return new Problem(issue.kind(), path, issue.option().flag().line(), issue.message());
    }

    private static Optional<Failure> validate(String base, JavaStartup java) {
        JvmLaunch launch = java.jvm();
        if (launch.launchLine() == 0 || launch.unresolved() || base.contains("$")
                || base.contains("semeru") || base.contains("openj9")) {
            return Optional.empty();
        }
        int version = JavaRuntimeImage.version(base).orElse(0);
        if (version < 8) {
            return Optional.empty();
        }
        List<Option> options = launch.advancedOptions();
        boolean ignore = options.stream().anyMatch(flag -> flag.flag().text().equals("-XX:+IgnoreUnrecognizedVMOptions"));
        boolean unlocked = false;
        LinkedHashMap<String, Option> active = new LinkedHashMap<>();
        for (Option option : options) {
            String flag = option.flag().text();
            boolean enabled = flag.startsWith("-XX:+");
            boolean disabled = flag.startsWith("-XX:-");
            String name = flag.substring(enabled || disabled ? 5 : 4);
            int separator = name.indexOf('=');
            if (separator >= 0) {
                name = name.substring(0, separator);
            }
            if (name.equals("UnlockExperimentalVMOptions")) {
                unlocked = enabled;
            }
            if (AOT.contains(name) && version >= 9 && version < 17 && !unlocked) {
                return Optional.of(new Failure(Kind.EXPERIMENTAL, option, "В JDK " + version + " флаг " + name
                        + " требует -XX:+UnlockExperimentalVMOptions перед ним. Проверьте порядок или удалите флаг."));
            }
            if (!ignore && removed(version, name)) {
                return Optional.of(new Failure(Kind.REMOVED_FLAG, option, "HotSpot " + version
                        + " не поддерживает параметр " + name + ". Удалите или замените его до запуска приложения."));
            }
            if (COMMON_GC.contains(name) || version >= 17 && MODERN_GC.contains(name)) {
                if (enabled) {
                    active.put(name, option);
                } else if (disabled) {
                    active.remove(name);
                }
            }
        }
        if (active.size() > 1) {
            return Optional.of(new Failure(Kind.COLLECTORS, active.sequencedValues().getLast(),
                    "Одновременно выбраны " + String.join(", ", active.keySet())
                            + ". JVM не запустится. Оставьте один сборщик мусора."));
        }
        return Optional.empty();
    }

    private static boolean removed(int version, String name) {
        return version >= 17 && (AOT.contains(name) || REMOVED.contains(name))
                || version >= 21 && name.equals("UseBiasedLocking");
    }
}
