package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.body.MethodDeclaration;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Secrets;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.privacy.PersonalData.Category;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class JavaPrivateData {
    private final SensitiveFindings findings;
    private final Set<Expression> examined = Collections.newSetFromMap(new IdentityHashMap<>());

    public JavaPrivateData(SensitiveFindings findings) {
        this.findings = findings;
    }

    public static void collect(ScanContext context, RedactionDictionary redactions,
                               List<SensitiveFindings.Finding> result) {
        List<SourceFile> sources = context.sources();
        Map<CompilationUnit, SensitiveFindings> files = new IdentityHashMap<>();
        for (SourceFile file : sources) {
            files.put(file.unit(), new SensitiveFindings(file.path(), redactions));
        }
        for (SourceFile file : sources) {
            new JavaPrivateData(files.get(file.unit())).read(file);
        }
        for (PersonalContracts.Use use : PersonalContracts.of(context)) {
            personal(use, files);
        }
        for (SourceFile file : sources) {
            files.get(file.unit()).collect(result);
        }
    }

    public void read(SourceFile source) {
        for (StringLiteralExpr string : source.nodesOf(StringLiteralExpr.class)) {
            inspect(string, string.asString());
        }
        for (TextBlockLiteralExpr block : source.nodesOf(TextBlockLiteralExpr.class)) {
            inspect(block, block.asString());
        }
        for (Comment comment : source.unit().getAllComments()) {
            String content = comment.getContent();
            if (interesting(content)) {
                findings.content(line(comment), content, true, true);
            }
        }
    }

    public static void personal(PersonalContracts.Use use, Map<CompilationUnit, SensitiveFindings> files) {
        Expression stored = origin(use.input(), files);
        if (use.category() == Category.EMAIL && stored.isLiteralExpr()) {
            // Целый литерал уже привязан к своей строке. Для составного адреса нужно пройти все ветви.
            return;
        }
        SensitiveFindings target = stored.findCompilationUnit().map(files::get).orElse(null);
        if (target == null) {
            return;
        }
        Expression value = stored.isLiteralExpr() ? stored : use.input();
        PersonalSites.literal(use.category(), value, use.paths(), (category, text) -> {
            boolean example = TestClasses.isInside(stored);
            if (category == Category.EMAIL) {
                target.content(line(stored), text, example, false);
            } else {
                target.identifier(line(stored), category, text, example);
            }
        });
    }

    /** Одно хранимое значение может передаваться сотнями вызовов. Привязываем находку к месту записи. */
    public static Expression origin(Expression value, Map<CompilationUnit, SensitiveFindings> origins) {
        Expression current = value;
        for (int i = 0; i < 12 && (current.isNameExpr() || current.isFieldAccessExpr()); i++) {
            Expression initial = ConstantDeclarations.variable(current).filter(ConstantDeclarations::stable)
                    .flatMap(VariableDeclarator::getInitializer).map(Nodes::unwrap).orElse(null);
            if (initial == null || initial == current || initial.findCompilationUnit().filter(origins::containsKey).isEmpty()) {
                break;
            }
            current = initial;
        }
        return current;
    }

    public void inspect(Expression literal, String plain) {
        Expression outer = combined(literal);
        if (outer != literal) {
            if (examined.add(outer)) {
                Optional<String> value = JavaCredentialSites.text(outer);
                if (value.isPresent()) {
                    classify(outer, value.get());
                    return;
                }
            } else if (interesting(plain) && JavaCredentialSites.text(outer).isPresent()) {
                return;
            }
        }
        if (interesting(plain)) {
            classify(literal, plain);
        }
    }

    public static boolean interesting(String text) {
        return text.length() >= 3 && (ContactText.hasAddressSignal(text) || text.contains("://") || text.contains("-----BEGIN ")
                || text.indexOf('=') >= 0 || text.length() >= 20 || text.chars().anyMatch(Character::isDigit));
    }

    public void classify(Expression value, String text) {
        int position = line(value);
        String label = label(value);
        boolean sample = TestClasses.isInside(value) || value.findAncestor(AnnotationExpr.class)
                .filter(annotation -> Set.of("Schema", "ExampleObject", "ApiModelProperty", "Operation", "Parameter")
                        .contains(annotation.getName().getIdentifier())).isPresent();
        boolean covered = Secrets.isSecretName(label) && !sample;
        Node parent = value.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr call) {
            covered |= !sample && JavaCredentialSites.arguments(call).stream().anyMatch(site -> site.value() == value);
        }
        findings.content(position, text, sample, !covered || text.contains("PRIVATE KEY"));
    }

    public static Expression combined(Expression literal) {
        Expression value = literal;
        while (value.getParentNode().orElse(null) instanceof Expression parent
                && (parent instanceof EnclosedExpr || parent instanceof BinaryExpr binary
                && binary.getOperator() == BinaryExpr.Operator.PLUS)) {
            value = parent;
        }
        return value;
    }

    public static String label(Expression expression) {
        Node parent = expression.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator declarator) {
            return declarator.getNameAsString();
        }
        if (parent instanceof AssignExpr assignment && assignment.getTarget().isNameExpr()) {
            return assignment.getTarget().asNameExpr().getNameAsString();
        }
        if (parent instanceof MethodCallExpr call) {
            if (call.getArguments().size() == 1) {
                return call.getNameAsString();
            }
            if (call.getArguments().size() == 2 && call.getArgument(1) == expression
                    && call.getArgument(0).isStringLiteralExpr()) {
                return call.getArgument(0).asStringLiteralExpr().asString();
            }
        }
        if (parent instanceof ReturnStmt) {
            return parent.findAncestor(MethodDeclaration.class).map(MethodDeclaration::getNameAsString).orElse("");
        }
        return "";
    }

    public static int line(Node site) {
        return site.getBegin().map(start -> start.line).orElse(1);
    }
}
