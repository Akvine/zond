package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class TestSharedStaticStateRule extends AbstractRule {
    private static final Set<String> ORDERED = Set.of("TestMethodOrder", "FixMethodOrder");
    private static final Set<String> MANAGED_FIELDS = Set.of("Container", "RegisterExtension", "Rule", "ClassRule",
            "Mock", "Spy", "InjectMocks", "Captor", "Autowired", "Inject", "Resource", "TempDir", "MockBean",
            "SpyBean", "MockitoBean", "MockitoSpyBean", "Mocked", "MockK", "SpringBean", "Value");

    @Override
    public String code() {
        return RuleCodes.TEST_SHARED_STATIC_STATE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует тесты и ищет статические поля, которые тесты меняют: результат начинает зависеть от порядка запуска";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            if (type.isInterface() || !TestClasses.isTestClass(type) || TestClasses.annotationNames(type).stream()
                    .anyMatch(ORDERED::contains)) {
                continue;
            }
            Map<String, VariableDeclarator> fields = new LinkedHashMap<>();
            for (FieldDeclaration field : type.getFields()) {
                if (!field.isStatic() || field.getAnnotations().stream()
                        .anyMatch(annotation -> MANAGED_FIELDS.contains(annotation.getName().getIdentifier()))) {
                    continue;
                }
                for (VariableDeclarator variable : field.getVariables()) {
                    fields.put(variable.getNameAsString(), variable);
                }
            }
            if (fields.isEmpty()) {
                continue;
            }
            Map<String, Node> changes = new TestStateChanges(type, fields).unisolated();
            fields.forEach((name, variable) -> {
                Node change = changes.get(name);
                if (change != null && !TestIdSequences.onlyGeneratesIds(type, variable)) {
                    violations.add(violation(sourceFile, change,
                            "Тест меняет статическое поле '" + name + "'. Состояние может сохраниться между"
                                    + " запусками, включая строки параметризованного теста. Проверьте, влияет ли"
                                    + " порядок выполнения на результат и нужно ли изолировать данные"));
                }
            });
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // Правило проверяет сами тесты
    @Override
    public boolean appliesToTests() {
        return true;
    }
}
