package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Comparator;
import java.util.List;

@Component
public final class ShrinkingCopyRule extends BufferShiftRule {
    @Override
    public String code() {
        return RuleCodes.SHRINKING_COPY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторное копирование остатка строки, массива или списка и сдвиг текста при удалении символов";
    }

    @Override
    public boolean insertion() {
        return false;
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = super.checkProject(sources);
        for (SourceFile source : sources) {
            for (AssignExpr write : source.nodesOf(AssignExpr.class)) {
                if (write.getOperator() == AssignExpr.Operator.ASSIGN && Loops.enclosingIteration(write).isPresent()) {
                    checkSlice(source, write, findings);
                }
            }
        }
        findings.sort(Comparator.comparing(Violation::file).thenComparingInt(Violation::line));
        return findings;
    }

    public void checkSlice(SourceFile source, AssignExpr write, List<Violation> findings) {
        Expression target = write.getTarget();
        ShrinkingCopy.Kind kind = ShrinkingCopy.kind(write);
        if (kind == null) {
            return;
        }
        AccumulatorLoop loop = AccumulatorLoop.find(write, target).orElse(null);
        if (loop == null) {
            return;
        }
        ShrinkingCopy copy = new ShrinkingCopy(CopyBindings.at(loop, write), kind);
        ShrinkingCopy.Removal cut = copy.classify(write.getValue());
        if (cut == ShrinkingCopy.Removal.UNKNOWN || cut == ShrinkingCopy.Removal.ZERO
                || smallInitialValue(loop, write, kind)) {
            return;
        }
        String advice = switch (kind) {
            case STRING -> "Храните смещение в исходной строке и извлекайте только нужный фрагмент";
            case ARRAY -> "Перемещайте границы диапазона и копируйте результат один раз";
            case LIST -> "Обходите список итератором или используйте очередь для извлечения с начала";
        };
        String cost = cut == ShrinkingCopy.Removal.DELIMITER
                ? "При частых разделителях" : "При удалении равных порций";
        Violation finding = violation(source, write, "В цикле заново копируется остаток '" + Nodes.text(target)
                + "'. " + cost + " суммарный объём работы достигает O(N²). " + advice);
        findings.add(cut == ShrinkingCopy.Removal.DELIMITER ? finding.withConfidence(Confidence.SUSPICION) : finding);
    }

    public boolean smallInitialValue(AccumulatorLoop loop, AssignExpr write, ShrinkingCopy.Kind kind) {
        if (kind == ShrinkingCopy.Kind.LIST || !(loop.declaration() instanceof VariableDeclarator local)
                || local.getInitializer().isEmpty() || !(local.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || Nodes.localBindingScope(local).flatMap(scope -> scope.findFirst(AssignExpr.class,
                other -> other != write && loop.refersTo(other.getTarget()))).isPresent()) {
            return false;
        }
        Expression initial = local.getInitializer().get();
        return kind == ShrinkingCopy.Kind.STRING ? smallText(initial) : IterationBounds.isSmallSource(initial);
    }

    public boolean smallText(Expression text) {
        return ConstantValues.evaluate(text).filter(String.class::isInstance)
                .map(String.class::cast).map(String::length).filter(IterationBounds::isSmallBound).isPresent();
    }
}
