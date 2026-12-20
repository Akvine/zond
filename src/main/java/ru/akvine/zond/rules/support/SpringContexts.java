package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;

import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.SourceIndexes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Общие факты о границах Spring. Контекст вызова вычисляется отдельно для каждой точки выполнения. */
public final class SpringContexts {
    public enum Scope {
        NONE, DECLARATIVE, SUPPORTS, CALLBACK, CALLBACK_SUPPORTS, POSSIBLE_CALLBACK, MANUAL, POSSIBLE_MANUAL, TEST;

        public boolean conditional() {
            return this == SUPPORTS || this == POSSIBLE_MANUAL
                    || this == CALLBACK_SUPPORTS || this == POSSIBLE_CALLBACK;
        }

        public boolean established() {
            return this != NONE && !conditional();
        }
    }

    public record Context(Scope entry, TransactionTemplates templates, List<ManualTransactions.Boundary> boundaries) {
        public boolean candidate() {
            return entry != Scope.NONE || templates.hasCallbacks() || !boundaries.isEmpty();
        }

        public Scope at(Node site) {
            return at(site, entry);
        }

        public boolean activeAt(Node site, boolean inherited) {
            return at(site, inherited ? Scope.DECLARATIVE : Scope.NONE).established();
        }

        private Scope at(Node site, Scope initial) {
            if (initial == Scope.TEST && !boundaries.isEmpty()) {
                initial = switch (ManualTransactions.at(site, boundaries, true)) {
                    case ACTIVE -> Scope.TEST;
                    case POSSIBLE -> Scope.POSSIBLE_MANUAL;
                    case INACTIVE -> Scope.NONE;
                };
            }
            Optional<TransactionTemplates.Propagation> mode = templates.at(site, initial.established());
            if (mode.isPresent()) {
                return switch (mode.get()) {
                    case ACTIVE -> Scope.CALLBACK;
                    case SUSPENDED -> Scope.NONE;
                    case SUPPORTS -> Scope.CALLBACK_SUPPORTS;
                    case UNKNOWN -> Scope.POSSIBLE_CALLBACK;
                };
            }
            if (CodeContexts.isDeferred(site)) {
                return Scope.NONE;
            }
            if (initial.established() || entry == Scope.TEST) {
                return initial;
            }
            return switch (ManualTransactions.at(site, boundaries)) {
                case ACTIVE -> Scope.MANUAL;
                case POSSIBLE -> Scope.POSSIBLE_MANUAL;
                case INACTIVE -> initial;
            };
        }
    }

    public record Candidate(SourceFile file, MethodDeclaration method, Context context) {}

    private final SourceIndexes.Slot<List<Candidate>> candidates = new SourceIndexes.Slot<>();
    private static final Context NONE = new Context(Scope.NONE, TransactionTemplates.empty(), List.of());
    private final OperationIndex operations;
    private final Map<MethodDeclaration, Context> contexts = Collections.synchronizedMap(new IdentityHashMap<>());

    public SpringContexts(OperationIndex operations) {
        this.operations = operations;
    }

    public List<Candidate> transactionalMethods(List<SourceFile> sources) {
        return candidates.get("SpringContexts", () -> {
            List<Candidate> methods = new ArrayList<>();
            for (SourceFile source : sources) {
                for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                    Context context = of(method);
                    if (context.candidate()) {
                        methods.add(new Candidate(source, method, context));
                    }
                }
            }
            return List.copyOf(methods);
        });
    }

    public Context of(MethodDeclaration method) {
        Context ready = contexts.get(method);
        if (ready != null) {
            return ready;
        }
        Context context = inspect(method);
        Context existing = contexts.putIfAbsent(method, context);
        return existing == null ? context : existing;
    }

    private Context inspect(MethodDeclaration method) {
        if (method.getBody().isEmpty()) {
            return NONE;
        }
        Scope entry = entryScope(method);
        List<Node> sites = operations.sitesOf(method);
        TransactionTemplates templates = TransactionTemplates.inspect(method, sites);
        List<ManualTransactions.Boundary> manual =
                entry.established() && entry != Scope.TEST ? List.of() : ManualTransactions.collect(sites, entry == Scope.TEST);
        return entry == Scope.NONE && !templates.hasCallbacks() && manual.isEmpty() ? NONE : new Context(entry, templates, manual);
    }

    public static Scope entryScope(MethodDeclaration method) {
        if (TestTransactions.completion(method) != TestTransactions.Completion.APPLICATION) {
            return Scope.TEST;
        }
        Optional<AnnotationExpr> annotation = TransactionalAnnotations.transactionOf(method);
        if (annotation.isEmpty()) {
            return TransactionScopes.containerManaged(method) ? Scope.DECLARATIVE : Scope.NONE;
        }
        return TransactionalAnnotations.supportsOnly(annotation.get()) ? Scope.SUPPORTS : Scope.DECLARATIVE;
    }
}
