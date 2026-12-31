package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;

import java.util.Set;

@UtilityClass
public class TestClasses {
    private final static Set<String> TEST_CLASS_ANNOTATIONS = Set.of("ExtendWith", "RunWith");
    private final static Set<String> TEST_METHOD_ANNOTATIONS = Set.of("Test", "ParameterizedTest", "RepeatedTest", "TestTemplate", "TestFactory");
    private final static String TEST_SUFFIX = "Test";

    /**
     * @return true, если узел находится внутри тестового класса, в том числе вложенного в тестовый
     */
    public boolean isInside(Node node) {
        Node current = node;
        while (current != null) {
            if (current instanceof TypeDeclaration<?> type && isTestClass(type)) {
                return true;
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    // У промежуточного класса фикстуры может не быть собственных @Test и @SpringBootTest.
    // Вспомогательный сервис из src/test без связи с тестовым классом проверяем как обычно.
    public boolean isFixture(SourceFile file, Node node) {
        return isInside(node) || ExecutionSources.test(file) && node.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(type -> !type.getExtendedTypes().isEmpty())
                .map(type -> ProjectDeclarations.of(type).ancestors(type).stream().anyMatch(TestClasses::isTestClass))
                .orElse(false);
    }

    public boolean isAnonymousBeanStub(SourceFile file, MethodDeclaration method) {
        return ExecutionSources.test(file) && Annotations.has(method, "Override")
                && method.getParentNode().orElse(null) instanceof ObjectCreationExpr anonymous
                && anonymous.getAnonymousClassBody().isPresent()
                && anonymous.findAncestor(MethodDeclaration.class, factory -> Annotations.has(factory, "Bean"))
                .isPresent();
    }

    // @SpringBootTest, @WebMvcTest, @DataJpaTest и т.п., @ExtendWith / @RunWith либо тестовые методы внутри
    // Вопрос задают о каждом проверяемом узле, поэтому здесь нет ни стримов, ни промежуточных коллекций
    public boolean isTestClass(TypeDeclaration<?> type) {
        for (AnnotationExpr annotation : type.getAnnotations()) {
            String name = annotation.getName().getIdentifier();
            if (name.endsWith(TEST_SUFFIX) || TEST_CLASS_ANNOTATIONS.contains(name)) {
                return true;
            }
        }
        for (BodyDeclaration<?> member : type.getMembers()) {
            if (member instanceof MethodDeclaration method && isTestMethod(method)) {
                return true;
            }
        }
        return false;
    }

    public boolean isTestMethod(MethodDeclaration method) {
        for (AnnotationExpr annotation : method.getAnnotations()) {
            String name = annotation.getName().getIdentifier();
            if (TEST_METHOD_ANNOTATIONS.contains(name)
                    || name.equals("FuzzTest") && libraryAnnotation(annotation, "com.code_intelligence.jazzer.junit.FuzzTest")
                    || name.equals("Property") && (libraryAnnotation(annotation, "net.jqwik.api.Property")
                            || libraryAnnotation(annotation, "com.pholser.junit.quickcheck.Property"))
                    || name.equals("Theory") && libraryAnnotation(annotation, "org.junit.experimental.theories.Theory")) {
                return true;
            }
        }
        return false;
    }

    public boolean libraryAnnotation(AnnotationExpr annotation, String owner) {
        String name = annotation.getNameAsString();
        return name.contains(".") ? name.equals(owner) : LibraryTypes.imported(annotation, owner, name);
    }

    // Сравниваем по простому имени, чтобы поймать и короткую, и полную запись аннотации
    public Set<String> annotationNames(NodeWithAnnotations<?> node) {
        return Annotations.names(node);
    }
}
