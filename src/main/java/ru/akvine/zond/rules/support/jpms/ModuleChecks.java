package ru.akvine.zond.rules.support.jpms;

import com.github.javaparser.ast.Node;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.files.JavaCompilation;
import ru.akvine.zond.rules.files.JavaVersions;
import ru.akvine.zond.rules.support.OrderedCycles;
import ru.akvine.zond.rules.support.Review;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Вычисляет связи между модулями один раз, независимо от порядка включённых правил. */
public final class ModuleChecks {
    public enum Kind {
        REQUIREMENT, BASE, CYCLE, PACKAGE, RECIPIENT, OPEN, USES, PROVIDES, ENUM_SERVICE, EMPTY,
        OWNER, INSTANTIATION, CONSTRUCTOR, SUBTYPE, FACTORY, LOADER, READS, ACCESS, UNNAMED, VERSION,
        SPLIT_PACKAGE, NULL_PROVIDER, FOREIGN_USES
    }

    public record Finding(Path file, int line, String message) {
    }

    private final Map<Kind, List<Finding>> findings = new EnumMap<>(Kind.class);
    private final NamedModules names;

    private ModuleChecks(ScanContext context) {
        names = NamedModules.of(context.sources());
        List<NamedModule> modules = names.modules();
        if (modules.isEmpty()) {
            return;
        }
        JavaVersions versions = JavaVersions.of(context);
        ModuleAccess access = new ModuleAccess(this);
        for (NamedModule module : modules) {
            ModuleDescriptorChecks descriptor = new ModuleDescriptorChecks(this, module);
            JavaCompilation build = versions.forSource(module.descriptor().path());
            descriptor.check(build);
            ServiceConsumers.consumers(this, module, descriptor.uses());
            access.check(module, build.modules());
        }
        cycles(modules);
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        ModuleChecks checks = context.indexes().module(ModuleChecks.class, () -> new ModuleChecks(context));
        for (Finding finding : checks.findings.getOrDefault(kind, List.of())) {
            scan.report(finding.file(), finding.line(), finding.message());
        }
    }

    public NamedModules names() {
        return names;
    }

    public void add(Kind kind, SourceFile file, Node node, String message) {
        int line = node.getBegin().map(position -> position.line).orElse(1);
        findings.computeIfAbsent(kind, key -> new ArrayList<>()).add(new Finding(file.path(), line, message));
    }

    private void cycles(List<NamedModule> modules) {
        Map<String, Set<String>> graph = new LinkedHashMap<>();
        for (NamedModule module : modules) {
            if (names.named(module.name()) == module) {
                graph.put(module.name(), module.dependencies().keySet());
            }
        }
        OrderedCycles cycles = new OrderedCycles(graph);
        for (String start : graph.keySet()) {
            List<String> chain = cycles.firstFrom(start);
            if (!chain.isEmpty()) {
                NamedModule from = names.named(chain.getLast());
                add(Kind.CYCLE, from.descriptor(), from.dependencies().get(start),
                        "Цикл requires: " + String.join(" → ", chain) + " → " + start + ".");
            }
        }
    }
}
