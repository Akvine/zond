package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CapacityFacts;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class JvmHeapExceedsContainerMemoryRule extends EnterpriseRule {
    public JvmHeapExceedsContainerMemoryRule() {
        super(RuleCodes.JVM_HEAP_EXCEEDS_CONTAINER_MEMORY_RULE_CODE,
                "Максимальная куча JVM достигает лимита памяти контейнера",
                ErrorLevel.CRITICAL, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.files(TextFileType.KUBERNETES)
                .forEach(
                        file -> {
                            for (Kubernetes.Workload workload : Kubernetes.workloads(file)) {
                                for (YamlNode container : workload.containers()) {
                                    YamlNode limit =
                                            container.get("resources").get("limits").get("memory");
                                    long bytes = CapacityFacts.bytes(limit.text(), false);
                                    if (bytes <= 0) {
                                        continue;
                                    }
                                    CapacityFacts.heap(container)
                                            .filter(
                                                    heap ->
                                                            CapacityFacts.bytes(heap, true)
                                                                    >= bytes)
                                            .ifPresent(
                                                    heap ->
                                                            scan.report(
                                                                    file.path(),
                                                                    limit.line(),
                                                                    container.get("name").text()
                                                                            + " запускается с -Xmx"
                                                                            + heap
                                                                            + " при лимите "
                                                                            + limit.text()
                                                                            + ". Оставьте место для нативной памяти"));
                                }
                            }
                        });
    }
}
