package ru.akvine.zond.rules.support.modulith;

import com.github.javaparser.ast.Node;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.OrderedCycles;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.architecture.ProjectTypeUses;
import ru.akvine.zond.rules.support.architecture.ProjectTypeUses.Use;
import ru.akvine.zond.rules.support.modulith.ModulithLayout.Boundary;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Все пять проверок читают один граф и не удерживают промежуточный индекс после построения. */
public final class ModulithAnalysis {
    public enum Kind {
        INTERNAL, RESTRICTED, UNKNOWN, NESTED, CYCLE
    }

    public record Finding(Kind kind, Node site, String message, List<Node> trace) {
    }

    private final List<Finding> findings = new ArrayList<>();

    private ModulithAnalysis(Review review) {
        for (ModulithRoot root : ModulithRoot.discover(review)) {
            ModulithLayout layout = new ModulithLayout(root, review.classes());
            if (layout.usable()) {
                inspect(root, layout, review);
            }
        }
    }

    public static void inspect(Review review, Kind kind) {
        ModulithAnalysis analysis = review.context().indexes().module(ModulithAnalysis.class,
                () -> new ModulithAnalysis(review));
        for (Finding finding : analysis.findings) {
            if (finding.kind() != kind) {
                continue;
            }
            List<Violation.Step> steps = new ArrayList<>();
            if (review.explainPaths()) {
                for (Node node : finding.trace()) {
                    steps.add(review.step(node, "Обращение между модулями", 0));
                }
            }
            review.report(finding.site(), finding.message(), steps);
        }
    }

    private void inspect(ModulithRoot root, ModulithLayout layout, Review review) {
        ProjectTypeUses types = new ProjectTypeUses(root.files());
        ModulithExports exports = new ModulithExports(layout, types, review.classes());
        ModulithAccess access = new ModulithAccess(layout, exports, root.shared());
        Set<String> invalid = new HashSet<>();
        for (Boundary source : layout.modules()) {
            access.invalid(source).ifPresent(message -> {
                invalid.add(source.id());
                source.annotation().ifPresent(marker ->
                        findings.add(new Finding(Kind.UNKNOWN, marker, message, List.of())));
            });
        }
        Map<String, Map<String, Node>> links = new TreeMap<>();
        for (SourceFile file : root.files()) {
            Boundary source = layout.owner(ModulithMetadata.namespace(file)).orElse(null);
            if (source == null) {
                continue;
            }
            for (Use use : types.references(file, ProjectTypeUses.View.COMPILED)) {
                Boundary target = layout.owner(use.target().pack()).orElse(null);
                if (target == null || source == target || !use.target().type().isPublic()) {
                    continue;
                }
                if (!source.open() && !target.open()) {
                    links.computeIfAbsent(source.id(), ignored -> new TreeMap<>())
                            .putIfAbsent(target.id(), use.site());
                }
                if (!invalid.contains(source.id())) {
                    access.violation(source, target, use.target()).ifPresent(kind -> report(kind, source, target, use));
                }
            }
        }
        cycles(links);
    }

    private void report(Kind kind, Boundary source, Boundary target, Use use) {
        String hint = switch (kind) {
            case RESTRICTED -> "Проверьте allowedDependencies и имя открытого интерфейса";
            case NESTED -> "Обратитесь через API родительского модуля " + target.parent();
            default -> "Используйте публичный API модуля или явно объявите @NamedInterface";
        };
        findings.add(new Finding(kind, use.site(), "Модуль " + source.id() + " обращается к "
                + use.target().name() + " из " + target.id() + ". " + hint, List.of(use.site(), use.target().type())));
    }

    private void cycles(Map<String, Map<String, Node>> links) {
        Map<String, Set<String>> graph = new LinkedHashMap<>();
        links.forEach((name, edges) -> graph.put(name, edges.keySet()));
        OrderedCycles order = new OrderedCycles(graph);
        Set<String> reported = new HashSet<>();
        for (String start : graph.keySet()) {
            if (reported.contains(start)) {
                continue;
            }
            List<String> cycle = order.firstFrom(start);
            if (cycle.isEmpty()) {
                continue;
            }
            reported.addAll(cycle);
            List<Node> path = new ArrayList<>();
            for (int i = 0; i < cycle.size(); i++) {
                String next = cycle.get((i + 1) % cycle.size());
                path.add(links.get(cycle.get(i)).get(next));
            }
            findings.add(new Finding(Kind.CYCLE, path.getFirst(), String.join(" → ", cycle) + " → " + start
                    + ". Рассмотрите выделение общего контракта или передачу события", List.copyOf(path)));
        }
    }
}
