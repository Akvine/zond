package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallChains;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.TransactionalAnnotations;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class WriteInReadOnlyTransactionRule extends AbstractRule implements ProjectRule {
    private static final RuleParameter MAX_CALL_DEPTH = new RuleParameter(
            "max-call-depth", 3, "На сколько вызовов вглубь от readOnly-метода искать запись; 0 - не искать");
    private static final Set<String> STORAGE_TYPES = Set.of("EntityManager", "JdbcTemplate", "JdbcOperations",
            "NamedParameterJdbcTemplate", "NamedParameterJdbcOperations", "MongoTemplate");

    // save, saveAll, deleteById, updateStatus, insert, removeAll, persist, merge и т.п.
    private static final List<String> WRITE_METHOD_PREFIXES =
            List.of("save", "delete", "update", "insert", "remove", "persist", "merge");

    // У коллекций и строк тоже есть remove / merge / insert / delete, но к БД они отношения не имеют
    private static final Set<String> NOT_STORAGE_TYPES = Set.of("String", "StringBuilder", "StringBuffer");
    private static final List<String> NOT_STORAGE_TYPE_SUFFIXES =
            List.of("List", "Set", "Map", "Queue", "Deque", "Collection");

    @Override
    public List<RuleParameter> parameters() {
        return List.of(MAX_CALL_DEPTH);
    }

    @Override
    public String code() {
        return RuleCodes.WRITE_IN_READ_ONLY_TRANSACTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет вызовы save / delete / update в методах с @Transactional(readOnly = true)"
                + " и в методах, которые они вызывают";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        CallGraph graph = CallGraph.of(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
                if (isReadOnlyEntry(method)) {
                    check(sourceFile, method, graph, violations);
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private void check(SourceFile sourceFile, MethodDeclaration method, CallGraph graph, List<Violation> violations) {
        Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (Nodes.enclosingCallable(call).orElse(null) != method || CodeContexts.isDeferred(call)) {
                continue;
            }
            findWrite(call, graph)
                    .filter(write -> reported.add(call))
                    .ifPresent(write -> violations.add(violation(sourceFile, call,
                            "Вызов '" + write + "' в методе '" + method.getNameAsString() + "'"
                                    + " с @Transactional(readOnly = true):"
                                    + " изменения могут не сохраниться или будут отклонены базой данных")
                            .withEvidence(FindingEvidence.at(call, FindingEvidence.Kind.INDIVIDUAL, List.of()))));
        }

        // Запись спрятана в вызванном методе: он выполняется в той же readOnly-транзакции
        for (CallGraph.Call call : graph.callsFrom(method)) {
            if (call.target() == method) {
                continue;
            }
            CallChains.findFrom(graph, call, value(MAX_CALL_DEPTH), this::hasOwnTransaction,
                            node -> findWrite(node, graph), CodeContexts::isDeferred)
                    .filter(found -> reported.add(call.site()))
                    .ifPresent(found -> violations.add(violation(sourceFile, call.site(),
                            "Вызов '" + call.site().getNameAsString() + "(...)' в методе '"
                                    + method.getNameAsString() + "' с @Transactional(readOnly = true) приводит"
                                    + " к записи '" + found.operation() + "' (через вызов " + found.chain() + "):"
                                    + " изменения могут не сохраниться или будут отклонены базой данных")
                            .withEvidence(found.evidence(call.site()))
                            .withConfidence(found.confidence(graph.isExact(call.site())))));
        }
    }

    // Приватные не учитываем: на них @Transactional не работает в принципе, это ловит отдельное правило
    private boolean isReadOnlyEntry(MethodDeclaration method) {
        return method.getBody().isPresent()
                && isClassMethod(method)
                && TransactionalAnnotations.transactionOf(method)
                .filter(TransactionalAnnotations::isReadOnly)
                .isPresent();
    }

    private boolean isClassMethod(MethodDeclaration method) {
        return method.getParentNode()
                .filter(parent -> parent instanceof ClassOrInterfaceDeclaration type && !type.isInterface())
                .isPresent();
    }

    // Метод с REQUIRES_NEW открывает свою транзакцию, @Async уходит в другой поток - readOnly вызывающего
    // на них не действует; о readOnly-методе правило сообщит отдельно, когда дойдет до него самого.
    // Обычный @Transactional присоединяется к уже открытой readOnly-транзакции и от записи не спасает
    private boolean hasOwnTransaction(CallGraph.Call call) {
        return isReadOnlyEntry(call.target()) || TransactionScopes.leavesTransaction(call.site(), call.target());
    }

    private Optional<String> findWrite(Node node, CallGraph graph) {
        if (!(node instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return Optional.empty();
        }
        String name = call.getNameAsString();
        Optional<MethodDeclaration> declaration = graph.declarationOf(call);
        boolean modifying = declaration.flatMap(target -> Annotations.find(target, "Modifying"))
                .filter(annotation -> AnnotationOrigin.matches(annotation, "org.springframework.data.jpa.repository"))
                .isPresent();
        if (!modifying && !isWriteMethod(name) && !"batchUpdate".equals(name)) {
            return Optional.empty();
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        if (!modifying && !isStorage(scope, call)) {
            return Optional.empty();
        }
        // audit.updateStatus(...) само похоже на запись, но у другого бина может быть своя транзакция.
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.isEmpty() && declaration.filter(target -> TransactionScopes.leavesTransaction(call, target)).isPresent()
                || !targets.isEmpty() && targets.stream().allMatch(target -> TransactionScopes.leavesTransaction(call, target))) {
            return Optional.empty();
        }
        return Optional.of(MethodCalls.receiverName(scope) + "." + name);
    }

    // У параметров и локальных переменных требуем явный тип хранилища. На полях учитываем и сервисы,
    // через которые выполняют запись. Одноименная переменная в соседней лямбде поле не скрывает.
    private boolean isStorage(Expression scope, MethodCallExpr call) {
        if (Types.isJdkType(scope)) {
            return false;
        }
        Optional<String> type = LocalTypes.typeOf(scope);
        if (type.filter(STORAGE_TYPES::contains).isPresent() || Repositories.isRepositoryByType(call)) {
            return true;
        }
        return LocalTypes.findDeclaration(scope)
                .flatMap(Node::getParentNode).filter(FieldDeclaration.class::isInstance).isPresent()
                && type.filter(this::isStorageType).isPresent();
    }

    // save, saveAll - да; saved, updatedAt - нет
    private boolean isWriteMethod(String methodName) {
        return WRITE_METHOD_PREFIXES.stream().anyMatch(prefix -> methodName.startsWith(prefix)
                && (methodName.length() == prefix.length() || Character.isUpperCase(methodName.charAt(prefix.length()))));
    }

    private boolean isStorageType(String typeName) {
        return !NOT_STORAGE_TYPES.contains(typeName)
                && NOT_STORAGE_TYPE_SUFFIXES.stream().noneMatch(typeName::endsWith);
    }

}
