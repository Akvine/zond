package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.ProjectWords;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public record KafkaTopics(List<Topic> topics) {
    private static final String MIN_ISR = "min.insync.replicas";
    private static final String BUILDER = "org.springframework.kafka.config.TopicBuilder";

    public record Topic(String name, long partitions, long replicas, long inSync, Node node, Path file, int line) {
        public void report(Review scan, String detail) {
            if (node != null) {
                scan.report(node, detail);
            } else {
                scan.report(file, line, detail);
            }
        }

        public boolean relevant(Modules modules, Node listener) {
            if (node != null) {
                return !modules.areSeparate(listener, node);
            }
            return !modules.hasSeveralApplications() || Modules.fileOf(listener)
                    .filter(path -> !modules.areSeparate(path, file)).isPresent();
        }
    }

    public static List<Topic> of(Review scan) {
        return scan.context().indexes().module(KafkaTopics.class, () -> build(scan)).topics();
    }

    private static KafkaTopics build(Review scan) {
        List<Topic> result = new ArrayList<>();
        if (ProjectWords.hasAny(scan.context().sources(), Set.of("TopicBuilder", "NewTopic"))) {
            scan.calls("name").filter(call -> call.getArguments().size() == 1 && call.getScope().isPresent())
                    .filter(call -> BUILDER.equals(Evidence.receiver(call))
                            || "TopicBuilder".equals(Evidence.receiver(call))
                            && LibraryTypes.compatible(call.getScope().orElseThrow(), "TopicBuilder", BUILDER))
                    .filter(call -> !TestClasses.isInside(call))
                    .forEach(call -> collect(scan, call, call.getArgument(0), -1, -1, result));
            scan.context().sources().forEach(file -> file.nodesOf(ObjectCreationExpr.class).stream()
                    .filter(call -> "NewTopic".equals(call.getType().getNameAsString())
                            && call.getArguments().size() == 3 && !TestClasses.isInside(call)
                            && LibraryTypes.compatible(call, "NewTopic", "org.apache.kafka.clients.admin.NewTopic"))
                    .forEach(call -> collect(scan, call, call.getArgument(0), number(call.getArgument(1)),
                            number(call.getArgument(2)), result)));
        }
        scan.files(TextFileType.KUBERNETES).filter(file -> file.lines().stream()
                .anyMatch(line -> line.contains("KafkaTopic"))).forEach(file -> collect(file, Kubernetes.of(scan.context()).documents(file), result));
        return new KafkaTopics(List.copyOf(result));
    }

    private static void collect(Review scan, Node start, Expression topic, long partitions, long replicas,
            List<Topic> result) {
        String name = AnnotationValues.text(topic, scan.classes()).orElse("");
        Node current = start;
        Node anchor = start;
        long inSync = -1;
        while (current.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().orElse(null) == current) {
            current = call;
            if (Evidence.named(call, "assignReplicas", "replicasAssignments")) {
                return;
            }
            if (call.getArguments().size() == 1) {
                switch (call.getNameAsString()) {
                    case "partitions" -> partitions = number(call.getArgument(0));
                    case "replicas" -> replicas = number(call.getArgument(0));
                    case "configs" -> {
                        inSync = minimum(call.getArgument(0));
                        anchor = call.getArgument(0);
                    }
                    default -> { }
                }
            } else if (Evidence.named(call, "config") && call.getArguments().size() == 2) {
                String key = key(call.getArgument(0));
                if (MIN_ISR.equals(key)) {
                    inSync = number(call.getArgument(1));
                    anchor = call.getArgument(1);
                } else if (key.isEmpty()) {
                    inSync = -1;
                }
            }
        }
        result.add(new Topic(name, partitions, replicas, inSync, anchor, null, 0));
    }

    private static long minimum(Expression value) {
        if (value instanceof MethodCallExpr map && Evidence.named(map, "of", "singletonMap")) {
            for (int i = 1; i < map.getArguments().size(); i += 2) {
                if (MIN_ISR.equals(key(map.getArgument(i - 1)))) {
                    return number(map.getArgument(i));
                }
            }
        }
        return -1;
    }

    private static String key(Expression value) {
        if (value.isFieldAccessExpr()
                && value.asFieldAccessExpr().getNameAsString().equals("MIN_IN_SYNC_REPLICAS_CONFIG")
                && value.asFieldAccessExpr().getScope().toString().endsWith("TopicConfig")
                && LibraryTypes.compatible(value, "TopicConfig", "org.apache.kafka.common.config.TopicConfig")) {
            return MIN_ISR;
        }
        return ConstantValues.evaluate(value).map(Object::toString).orElse("");
    }

    private static long number(Expression value) {
        return ConstantValues.evaluate(value).map(Object::toString).map(Evidence::positive).orElse(-1L);
    }

    private static void collect(TextFile file, List<YamlNode> documents, List<Topic> result) {
        for (YamlNode doc : documents) {
            if (!doc.get("apiVersion").text().startsWith("kafka.strimzi.io/") || !doc.get("kind").is("KafkaTopic")) {
                continue;
            }
            YamlNode spec = doc.get("spec");
            String name = spec.get("topicName").exists() ? spec.get("topicName").text()
                    : doc.get("metadata").get("name").text();
            YamlNode setting = spec.get("config").get(MIN_ISR);
            result.add(new Topic(name, Evidence.positive(spec.get("partitions").text()),
                    Evidence.positive(spec.get("replicas").text()), Evidence.positive(setting.text()),
                    null, file.path(), setting.line()));
        }
    }
}
