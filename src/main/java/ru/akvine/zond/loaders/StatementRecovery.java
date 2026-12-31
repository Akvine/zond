package ru.akvine.zond.loaders;

import com.github.javaparser.GeneratedJavaParserConstants;
import com.github.javaparser.JavaToken;
import com.github.javaparser.ParseResult;
import com.github.javaparser.Position;
import com.github.javaparser.Range;
import com.github.javaparser.Token;
import com.github.javaparser.TokenRange;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.stmt.UnparsableStmt;
import ru.akvine.zond.models.IncompleteMethod;
import ru.akvine.zond.models.JavaParseDiagnostic;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Сохраняет исходное дерево только при одной локализованной ошибке и целых соседних методах. */
public final class StatementRecovery {
    private StatementRecovery() {
    }

    public static Optional<JavaSyntaxRecovery.Attempt> recover(Path file, ParseResult<CompilationUnit> parsed,
                                                               Token previous, String reason) {
        CompilationUnit unit = parsed.getResult().orElse(null);
        if (unit == null || unit.getParsed() != Node.Parsedness.PARSED || parsed.getProblems().size() != 1
                || previous.next.kind == GeneratedJavaParserConstants.EOF || previous.endLine < 1
                || previous.endColumn < 1) {
            return Optional.empty();
        }
        List<UnparsableStmt> holes = unit.findAll(UnparsableStmt.class);
        if (holes.size() != 1) {
            return Optional.empty();
        }
        UnparsableStmt hole = holes.getFirst();
        Position error = new Position(previous.endLine, previous.endColumn);
        MethodDeclaration method = hole.findAncestor(MethodDeclaration.class).orElse(null);
        if (method == null || !(method.getParentNode().orElse(null) instanceof TypeDeclaration<?>)
                || method.getBody().isEmpty() || method.getRange().isEmpty()
                || hole.getRange().filter(range -> range.contains(error)).isEmpty()) {
            return Optional.empty();
        }
        TokenRange tokens = method.getBody().get().getTokenRange().orElse(null);
        if (tokens == null || tokens.getBegin().getKind() != GeneratedJavaParserConstants.LBRACE
                || tokens.getEnd().getKind() != GeneratedJavaParserConstants.RBRACE) {
            return Optional.empty();
        }
        Range range = method.getRange().get();
        boolean intact = unit.findFirst(MethodDeclaration.class, other -> other != method && other.getBody().isPresent()
                && other.getRange().filter(body -> body.end.isBefore(range.begin) || body.begin.isAfter(range.end))
                .isPresent()).isPresent();
        if (!intact) {
            return Optional.empty();
        }
        Set<String> names = new HashSet<>();
        for (JavaToken token : tokens) {
            if (token.getCategory().isIdentifier()) {
                names.add(token.getText());
            }
        }
        new IncompleteMethod(range.begin.line, range.end.line, names).mark(unit);
        unit.setStorage(file, StandardCharsets.UTF_8);
        String message = reason + ". В методе на строках " + range.begin.line + "–" + range.end.line
                + " одна инструкция не разобрана. Выводы об использовании переменных ограничены";
        Token token = previous.next;
        JavaParseDiagnostic diagnostic = new JavaParseDiagnostic(file, token.beginLine, token.beginColumn, message, true);
        return Optional.of(new JavaSyntaxRecovery.Attempt(Optional.of(unit), diagnostic));
    }
}
