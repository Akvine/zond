package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LogBindings.Field;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Secrets;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

public final class SecretReads {
    private static final Pattern GETTER = Pattern.compile("^get[A-Z].*$");
    private static final Pattern CONSTANT_NAME = Pattern.compile("^[A-Z][A-Z0-9_]*$");
    // Обертки и общие контейнеры: по чтению entry.getValue() не понять, что именно прочитали
    private static final Set<String> CARRIER_TYPES = Set.of(
            "Object", "String", "Map", "Entry", "List", "Optional", "ResponseEntity", "HttpEntity", "JsonNode",
            "ObjectNode", "Pair", "Tuple", "AtomicReference");
    private static final Set<String> CARRIER_GETTERS = Set.of(
            "getValue", "getKey", "getBody", "getData", "getContent", "getResult", "getPayload", "getObject",
            "getLeft", "getRight", "getFirst", "getSecond", "getClass");
    private static final int LONG_CHAIN = 2;

    private final Map<String, String> reads;

    public SecretReads(List<SourceFile> sources) {
        this.reads = secretReads(sources);
    }

    public Optional<String> otherUse(List<Field> fields) {
        if (reads.isEmpty()) {
            return Optional.empty();
        }
        for (Field field : fields) {
            Expression value = Nodes.unwrap(field.value());
            if (value.isNameExpr() && Secrets.isProtectedName(DiagnosticLabels.name(value))) {
                continue;
            }
            Optional<String> place = readSignature(LocalTypes.initialExpression(value)).map(reads::get);
            if (place.isPresent()) {
                return place;
            }
        }
        return Optional.empty();
    }

    public boolean isSecretVariable(String name) {
        return Secrets.isSecretName(name) && !CONSTANT_NAME.matcher(name).matches();
    }

    /**
     * Чтения, которые где-то в проекте принимают как секрет: {@code String token = payload.getMessage().getText()}.
     * То же чтение, записанное в лог в другом месте, выдает секрет, когда в нем приходит именно он
     *
     * @return подпись чтения -> место, где значение названо секретом
     */
    public Map<String, String> secretReads(List<SourceFile> sourceFiles) {
        Map<String, String> reads = new HashMap<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (VariableDeclarator variable : sourceFile.nodesOf(VariableDeclarator.class)) {
                String name = variable.getNameAsString();
                variable.getInitializer()
                        .filter(value -> isSecretVariable(name) && !TestClasses.isInside(variable))
                        .flatMap(this::readSignature)
                        .ifPresent(read -> reads.putIfAbsent(read, place(sourceFile, variable, name)));
            }
            for (AssignExpr assignment : sourceFile.nodesOf(AssignExpr.class)) {
                Expression target = Nodes.unwrap(assignment.getTarget());
                if ((target.isNameExpr() || target.isFieldAccessExpr()) && isSecretVariable(DiagnosticLabels.name(target))
                        && !TestClasses.isInside(assignment)) {
                    String place = place(sourceFile, assignment, DiagnosticLabels.name(target));
                    readSignature(assignment.getValue()).ifPresent(read -> reads.putIfAbsent(read, place));
                }
            }
        }
        return reads;
    }

    public String place(SourceFile sourceFile, Node node, String name) {
        return sourceFile.path().getFileName() + ":" + node.getBegin().map(position -> position.line).orElse(0)
                + " ('" + name + "')";
    }

    /**
     * Цепочка геттеров от переменной известного типа: {@code payload.getMessage().getText()} у Payload. Короткая
     * цепочка ({@code field.getText()}) совпадает только вместе с именем переменной: у одного типа одним
     * геттером читают разное
     */
    public Optional<String> readSignature(Expression expression) {
        Expression current = Nodes.unwrap(expression);
        List<String> getters = new ArrayList<>();
        while (current.isMethodCallExpr() && current.asMethodCallExpr().getArguments().isEmpty()
                && current.asMethodCallExpr().getScope().isPresent()
                && GETTER.matcher(current.asMethodCallExpr().getNameAsString()).matches()) {
            getters.add(0, current.asMethodCallExpr().getNameAsString());
            current = Nodes.unwrap(current.asMethodCallExpr().getScope().get());
        }
        if (getters.isEmpty() || !current.isNameExpr()
                || CARRIER_GETTERS.contains(getters.get(getters.size() - 1))) {
            return Optional.empty();
        }
        String root = current.asNameExpr().getNameAsString();
        return LocalTypes.typeOf(current)
                .filter(type -> !CARRIER_TYPES.contains(type))
                .map(type -> type + (getters.size() < LONG_CHAIN ? "#" + root : "") + "." + String.join(".", getters));
    }
}
