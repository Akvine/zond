package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.web.ServletCalls.Event;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Один проход на модуль. На каждом пути отделяет запросы, ответы и отложенные обработчики друг от друга. */
public final class ServletContracts {
    public enum Kind {
        OUTPUT, INPUT, ENCODING, COMMITTED, METADATA, BUFFER, TERMINATED,
        NO_BODY, STATUS_RANGE, FORBIDDEN_LENGTH, RETRY_AFTER, BYTE_COUNT
    }

    private static final PerSources<ServletContracts> INDEX = new PerSources<>();
    private final Map<Kind, List<ResponseContracts.Finding>> findings = new EnumMap<>(Kind.class);
    private final Map<Kind, Set<Node>> reported = new EnumMap<>(Kind.class);

    private ServletContracts(List<SourceFile> sources) {
        for (SourceFile source : sources) {
            ServletCalls.sequences(source).forEach(this::check);
        }
        reported.clear();
    }

    public static void inspect(Review scan, Kind kind) {
        ServletContracts index = INDEX.get(scan.context().sources(), ServletContracts::new);
        for (ResponseContracts.Finding finding : index.findings.getOrDefault(kind, List.of())) {
            scan.reportAt(finding.node(), finding.detail());
        }
    }

    public static void http(Review scan, ResponseContracts.Kind kind) {
        switch (kind) {
            case NO_BODY -> inspect(scan, Kind.NO_BODY);
            case STATUS_RANGE -> inspect(scan, Kind.STATUS_RANGE);
            case FORBIDDEN_LENGTH -> inspect(scan, Kind.FORBIDDEN_LENGTH);
            case RETRY_AFTER -> inspect(scan, Kind.RETRY_AFTER);
            case BYTE_COUNT -> inspect(scan, Kind.BYTE_COUNT);
            default -> {
                // Проверки аннотаций относятся только к обработчикам Spring.
            }
        }
    }

    private void check(Node owner, List<Event> events) {
        SpringConditions conditions = SpringConditions.forNode(owner);
        TypeDeclaration<?> type = owner.findAncestor(TypeDeclaration.class).orElse(null);
        if (type != null && conditions.match(type) == SpringConditions.Match.NO
                || owner instanceof MethodDeclaration method && conditions.match(method) == SpringConditions.Match.NO) {
            return;
        }
        ResponsePath.explore(owner, owner, path -> {
            Map<Node, ServletLifecycle> states = new IdentityHashMap<>();
            ServletReferences references = new ServletReferences(path);
            for (Event event : events) {
                if (!path.reachable(event.end(), owner)) {
                    continue;
                }
                ServletReferences.Target target = references.resolve(event);
                if (target != null) {
                    ServletLifecycle state = states.computeIfAbsent(target.node(), key -> new ServletLifecycle(this, path));
                    state.apply(event, target.request());
                }
            }
            states.values().forEach(ServletLifecycle::finish);
        });
    }

    public void add(Kind kind, Node node, String detail) {
        if (reported.computeIfAbsent(kind, key -> Collections.newSetFromMap(new IdentityHashMap<>())).add(node)) {
            findings.computeIfAbsent(kind, key -> new ArrayList<>()).add(new ResponseContracts.Finding(node, detail));
        }
    }
}
