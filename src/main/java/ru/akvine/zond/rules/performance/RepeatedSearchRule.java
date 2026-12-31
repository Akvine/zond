package ru.akvine.zond.rules.performance;

import org.springframework.beans.factory.annotation.Value;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;

import java.util.List;

/** Настройка версии нужна для проверки, действительно ли count() обходит поток. */
public abstract class RepeatedSearchRule extends AbstractRule implements ProjectRule {
    private int targetJava;

    @Value("${zond.scan.target-java:0}")
    public void setTargetJava(int targetJava) {
        this.targetJava = targetJava;
    }

    public int targetJava() {
        return targetJava;
    }

    public MembershipSources inputs(List<SourceFile> sources) {
        return new MembershipSources(sources, targetJava);
    }
}
