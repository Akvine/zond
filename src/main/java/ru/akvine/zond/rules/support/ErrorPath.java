package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import java.nio.file.Path;
import java.util.*;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.models.Violation.Step;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.flow.FlowAnalysis.Finding;

/** Переводит узлы в позиции исходников. В отчёте не остаются ссылки на деревья разбора. */
public final class ErrorPath {
    private final Map<CompilationUnit, Path> files = new IdentityHashMap<>();

    public ErrorPath(List<SourceFile> sources) {
        sources.forEach(file -> files.put(file.unit(), file.path()));
    }

    public Optional<Path> file(Node site) {
        return site.findCompilationUnit().map(files::get);
    }

    public static Violation selfInvocation(
            Violation issue, SourceFile file, MethodCallExpr call, MethodDeclaration target, String annotation) {
        ErrorPath paths = new ErrorPath(List.of(file));
        return issue.withSteps(List.of(
                paths.step(call, "прямой вызов " + target.getNameAsString() + "()", 0),
                paths.step(target.getName(), "Spring-прокси не применяет @" + annotation, 0)));
    }

    public Step step(Node site, String action, int task) {
        Path path = file(site).orElseThrow();
        String owner = site.findAncestor(TypeDeclaration.class)
                .map(t -> t.getNameAsString() + ".")
                .orElse("");
        String method = site.findAncestor(CallableDeclaration.class)
                .map(m -> m.getNameAsString() + " · ")
                .orElse("");
        return new Step(path, site.getBegin().map(p -> p.line).orElse(1), owner + method + action, task);
    }

    public List<Step> flow(FlowAnalysis.Finding finding) {
        List<Step> result = new ArrayList<>();
        for (Finding current = finding; current != null; current = current.cause()) {
            Node site = current.node();
            if (file(site).isEmpty()) {
                continue;
            }
            List<Step> branches = new ArrayList<>();
            for (Node node = site; node.getParentNode().isPresent() && branches.size() < 5; ) {
                Node parent = node.getParentNode().get();
                if (parent instanceof CallableDeclaration<?>) {
                    break;
                }
                if (parent instanceof IfStmt branch && node != branch.getCondition()) {
                    branches.add(condition(branch.getCondition(), node == branch.getThenStmt()));
                } else if (parent instanceof ConditionalExpr choice && node != choice.getCondition()) {
                    branches.add(condition(choice.getCondition(), node == choice.getThenExpr()));
                }
                node = parent;
            }
            List<Step> facts = new ArrayList<>(branches.reversed());
            Node origin = current.origin();
            if (origin != null && origin != site && file(origin).isPresent()) {
                Step source = step(origin, "источник значения", 0);
                facts.add(source);
                if (facts.stream().allMatch(s -> s.file().equals(source.file()))) {
                    facts.sort(Comparator.comparingInt(Step::line));
                }
            }
            if (facts.isEmpty() && result.isEmpty() && current.cause() == null) {
                site.findAncestor(CallableDeclaration.class)
                        .ifPresent(m -> facts.add(step(m.getName(), "вход в метод", 0)));
            }
            result.addAll(facts);
            String action = current.cause() != null && site instanceof MethodCallExpr call
                    ? "вызов " + call.getNameAsString() + "()"
                    : current.message();
            result.add(step(site, action, 0));
        }
        return result;
    }

    private Step condition(Expression site, boolean taken) {
        boolean simple = site.isNameExpr()
                || site instanceof BinaryExpr binary && operand(binary.getLeft()) && operand(binary.getRight());
        String expression = simple ? " «" + site + "»" : "";
        return step(site, "условие" + expression + (taken ? " истинно" : " ложно"), 0);
    }

    private boolean operand(Expression e) {
        return e.isNameExpr() || e.isIntegerLiteralExpr() || e.isBooleanLiteralExpr() || e.isNullLiteralExpr();
    }
}
