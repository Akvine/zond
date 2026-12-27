package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Вычисляет итоговую политику Spring для каждого обработчика или регистрации в модуле. */
public final class CorsPolicies {
    public record Finding(Node node, boolean invalid, boolean credentials, String detail) {
    }

    private static final String CROSS = "CrossOrigin";
    private static final String PACKAGE = "org.springframework.web.bind.annotation";
    private static final PerSources<CorsPolicies> INDEX = new PerSources<>();
    private final Map<SourceFile, List<Finding>> policies = new IdentityHashMap<>();

    private CorsPolicies(List<SourceFile> sources) {
        for (SourceFile source : sources) {
            Index index = new Index();
            annotations(source, index::add);
            CorsUpdates.collect(source, index::add);
            if (!index.isEmpty()) {
                policies.put(source, index.sorted());
            }
        }
    }

    public static CorsPolicies of(List<SourceFile> sources) {
        return INDEX.get(sources, CorsPolicies::new);
    }

    public List<Finding> forFile(SourceFile file) {
        return policies.getOrDefault(file, List.of());
    }

    public static void incompatible(Review scan) {
        List<SourceFile> sources = scan.context().sources();
        CorsPolicies policies = of(sources);
        for (SourceFile source : sources) {
            for (Finding finding : policies.forFile(source)) {
                if (finding.invalid()) {
                    scan.reportAt(finding.node(), finding.detail());
                }
            }
        }
    }

    private static void annotations(SourceFile source, Consumer<Finding> output) {
        Map<TypeDeclaration<?>, AnnotationExpr> classes = new IdentityHashMap<>();
        Map<MethodDeclaration, AnnotationExpr> methods = new IdentityHashMap<>();
        for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
            if (!annotation.getName().getIdentifier().equals(CROSS) || !AnnotationOrigin.matches(annotation, PACKAGE)
                    || !LibraryTypes.compatible(annotation, CROSS, PACKAGE + "." + CROSS)) {
                continue;
            }
            Node parent = annotation.getParentNode().orElse(null);
            if (parent instanceof TypeDeclaration<?> type) {
                classes.put(type, annotation);
            } else if (parent instanceof MethodDeclaration method) {
                methods.put(method, annotation);
            }
        }
        for (Map.Entry<TypeDeclaration<?>, AnnotationExpr> item : classes.entrySet()) {
            TypeDeclaration<?> owner = item.getKey();
            if (excluded(owner)) {
                owner.getMethods().forEach(methods::remove);
                continue;
            }
            boolean mapped = false;
            for (MethodDeclaration method : owner.getMethods()) {
                AnnotationExpr onMethod = methods.remove(method);
                if (onMethod != null || Mappings.find(method).isPresent()) {
                    mapped = true;
                    if (SpringConditions.forNode(method).match(method) != SpringConditions.Match.NO) {
                        analyze(item.getValue(), onMethod, output);
                    }
                }
            }
            if (!mapped) {
                analyze(item.getValue(), null, output);
            }
        }
        methods.forEach((method, annotation) -> {
            TypeDeclaration<?> owner = method.findAncestor(TypeDeclaration.class).orElse(null);
            if (owner != null && !excluded(owner) && SpringConditions.forNode(method).match(method) != SpringConditions.Match.NO) {
                analyze(null, annotation, output);
            }
        });
    }

    private static boolean excluded(TypeDeclaration<?> owner) {
        return Annotations.has(owner, "FeignClient") || SpringConditions.forNode(owner).match(owner) == SpringConditions.Match.NO;
    }

    private static void analyze(AnnotationExpr type, AnnotationExpr method, Consumer<Finding> output) {
        CorsPolicy policy = new CorsPolicy(true);
        if (type != null) {
            policy.annotation(type);
        }
        if (method != null) {
            policy.annotation(method);
        }
        policy.defaults(type != null ? type : method);
        Finding finding = policy.finding();
        if (finding != null) {
            output.accept(finding);
        }
    }

    public static final class Index {
        private final Map<Node, Finding> rejected = new IdentityHashMap<>();
        private final Map<Node, Finding> allowed = new IdentityHashMap<>();

        public void add(Finding finding) {
            Map<Node, Finding> group = finding.invalid() ? rejected : allowed;
            group.merge(finding.node(), finding, (first, second) -> first.credentials() ? first : second);
        }

        public boolean isEmpty() {
            return rejected.isEmpty() && allowed.isEmpty();
        }

        public List<Finding> sorted() {
            List<Finding> result = new ArrayList<>(allowed.values());
            result.addAll(rejected.values());
            result.sort(Comparator.comparing((Finding finding) -> finding.node().getBegin().orElseThrow())
                    .thenComparing(Finding::invalid).thenComparing(Finding::detail));
            return List.copyOf(result);
        }
    }
}
