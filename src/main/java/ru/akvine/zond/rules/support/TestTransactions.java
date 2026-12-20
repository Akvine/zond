package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Транзакция теста завершается слушателем TestContext, а не перехватчиком сервиса. */
public final class TestTransactions {
    private static final Set<String> TESTS = Set.of(
            "Test", "ParameterizedTest", "RepeatedTest", "TestTemplate", "BeforeEach", "AfterEach", "Before", "After");
    private static final Set<String> CONTEXTS = Set.of(
            "SpringBootTest", "SpringJUnitConfig", "SpringJUnitWebConfig", "DataJpaTest", "DataJdbcTest",
            "JdbcTest", "JooqTest", "ContextConfiguration", "SpringBatchTest", "WebMvcTest");
    private static final Set<String> TRANSACTIONAL_TESTS = Set.of("DataJpaTest", "DataJdbcTest", "JdbcTest", "JooqTest");
    private static final Set<String> COMPLETION = Set.of("Commit", "Rollback");
    private static final Set<String> CONTROL = Set.of("flagForRollback", "flagForCommit", "start", "end");

    public enum Completion {
        APPLICATION, ROLLBACK, COMMIT, PROGRAMMATIC
    }

    private TestTransactions() {
    }

    public static Completion completion(MethodDeclaration method) {
        if (method.isPrivate() || method.isStatic() || method.getAnnotations().isEmpty()
                || !Annotations.hasAny(method, TESTS) && Annotations.findCarried(method, TESTS).isEmpty()) {
            return Completion.APPLICATION;
        }
        List<NodeWithAnnotations<?>> hierarchy = new ArrayList<>();
        hierarchy.add(method);
        TypeDeclaration<?> type = method.findAncestor(TypeDeclaration.class).orElse(null);
        while (type != null) {
            hierarchy.add(type);
            hierarchy.addAll(ProjectDeclarations.of(type).ancestors(type));
            type = type.findAncestor(TypeDeclaration.class).orElse(null);
        }
        if (hierarchy.stream().noneMatch(TestTransactions::hasContext) || !transactional(hierarchy)) {
            return Completion.APPLICATION;
        }
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (controlsTransaction(call)) {
                return Completion.PROGRAMMATIC;
            }
        }
        for (NodeWithAnnotations<?> owner : hierarchy) {
            AnnotationExpr completion = Annotations.findEffective(owner, COMPLETION).orElse(null);
            if (completion == null) {
                continue;
            }
            if (completion.getName().getIdentifier().equals("Commit")) {
                return Completion.COMMIT;
            }
            Expression value = rollbackValue(completion);
            return value != null && value.isBooleanLiteralExpr() && !value.asBooleanLiteralExpr().getValue()
                    ? Completion.COMMIT : Completion.ROLLBACK;
        }
        return Completion.ROLLBACK;
    }

    private static boolean transactional(List<NodeWithAnnotations<?>> hierarchy) {
        for (NodeWithAnnotations<?> owner : hierarchy) {
            AnnotationExpr transaction = TransactionalAnnotations.find(owner).orElse(null);
            if (transaction != null) {
                return !TransactionalAnnotations.excludesTransaction(transaction);
            }
            if (Annotations.findEffective(owner, TRANSACTIONAL_TESTS).isPresent()) {
                return true;
            }
        }
        return false;
    }

    public static boolean controlsTransaction(MethodCallExpr call) {
        return CONTROL.contains(call.getNameAsString()) && call.getArguments().isEmpty()
                && call.getScope().map(MethodCalls::receiverName).filter("TestTransaction"::equals).isPresent();
    }

    private static Expression rollbackValue(AnnotationExpr annotation) {
        if (annotation.isSingleMemberAnnotationExpr()) {
            return annotation.asSingleMemberAnnotationExpr().getMemberValue();
        }
        if (annotation.isNormalAnnotationExpr()) {
            return annotation.asNormalAnnotationExpr().getPairs().stream()
                    .filter(pair -> pair.getNameAsString().equals("value")).map(pair -> pair.getValue())
                    .findFirst().orElse(null);
        }
        return null;
    }

    private static boolean hasContext(NodeWithAnnotations<?> owner) {
        if (Annotations.hasAny(owner, CONTEXTS) || Annotations.findCarried(owner, CONTEXTS).isPresent()) {
            return true;
        }
        return owner.getAnnotations().stream()
                .filter(annotation -> Set.of("RunWith", "ExtendWith").contains(annotation.getName().getIdentifier()))
                .map(AnnotationExpr::toString)
                .anyMatch(value -> value.contains("SpringRunner") || value.contains("SpringExtension")
                        || value.contains("SpringJUnit4ClassRunner"));
    }
}
