package ru.akvine.zond;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.AccessSpecifier;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import com.github.javaparser.ast.type.VarType;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Проверяем исходники анализатора и тестов. Java-примеры в строках должны оставаться без изменений. */
public class JavaStyleTest {
    @Test
    public void explicitTypesAccessAndBraces() throws IOException {
        JavaParser parser = new JavaParser(new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setAttributeComments(false)
                .setStoreTokens(false));
        List<String> problems = new ArrayList<>();
        for (String root : List.of("src/main/java", "src/test/java", "src/indexer/java")) {
            try (Stream<Path> paths = Files.walk(Path.of(root))) {
                for (Path file : paths.filter(path -> path.toString().endsWith(".java")).toList()) {
                    CompilationUnit unit = parser.parse(file).getResult()
                            .orElseThrow(() -> new AssertionError("Не удалось разобрать " + file));
                    unit.walk(node -> {
                        if (missingAccess(node) || missingBraces(node) || node instanceof VarType) {
                            problems.add(file + ":" + node.getBegin().map(position -> position.line).orElse(0)
                                    + " " + node.getClass().getSimpleName());
                        }
                    });
                }
            }
        }
        assertThat(problems).isEmpty();
    }

    public boolean missingAccess(Node node) {
        if (node instanceof CallableDeclaration<?> method) {
            return method.getAccessSpecifier() == AccessSpecifier.NONE;
        }
        if (node instanceof CompactConstructorDeclaration constructor) {
            return constructor.getAccessSpecifier() == AccessSpecifier.NONE;
        }
        return node instanceof TypeDeclaration<?> type
                && type.getParentNode().orElse(null) instanceof TypeDeclaration<?>
                && type.getAccessSpecifier() == AccessSpecifier.NONE;
    }

    public boolean missingBraces(Node node) {
        if (node instanceof IfStmt branch) {
            return !branch.getThenStmt().isBlockStmt()
                    || branch.getElseStmt().filter(other -> !other.isBlockStmt() && !other.isIfStmt()).isPresent();
        }
        return node instanceof ForStmt loop && !loop.getBody().isBlockStmt()
                || node instanceof ForEachStmt each && !each.getBody().isBlockStmt()
                || node instanceof WhileStmt condition && !condition.getBody().isBlockStmt()
                || node instanceof DoStmt repeat && !repeat.getBody().isBlockStmt();
    }
}
