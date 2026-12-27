package ru.akvine.zond.rules.support.cache;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import org.springframework.expression.spel.SpelNode;
import org.springframework.expression.spel.ast.CompoundExpression;
import org.springframework.expression.spel.ast.Indexer;
import org.springframework.expression.spel.ast.InlineList;
import org.springframework.expression.spel.ast.IntLiteral;
import org.springframework.expression.spel.ast.Literal;
import org.springframework.expression.spel.ast.OpPlus;
import org.springframework.expression.spel.ast.PropertyOrFieldReference;
import org.springframework.expression.spel.ast.VariableReference;
import org.springframework.expression.spel.standard.SpelExpressionParser;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Нормализует дерево ключа. SpEL разбирается без вычисления выражений и доступа к объектам приложения. */
public record CacheKey(String shape, List<Binding> bindings, boolean projected) {
    private static final SpelExpressionParser PARSER = new SpelExpressionParser();
    private static final Pattern POSITION = Pattern.compile("[pa](\\d{1,4})");
    private static final int MAX_LENGTH = 2048;
    private static final int MAX_DEPTH = 32;
    private static final Map<String, String> BOXES = Map.of(
            "long", "Long", "int", "Integer", "short", "Short", "char", "Character",
            "byte", "Byte", "boolean", "Boolean", "double", "Double", "float", "Float");
    private static final CacheKey UNKNOWN = new CacheKey("", List.of(), false);

    public enum Match {
        SAME, DIFFERENT, UNKNOWN
    }

    public record Binding(int position, String name) {
    }

    public static CacheKey of(CacheOperations.Operation op) {
        if (op.customKey() || op.allEntries() || op.key().length() > MAX_LENGTH) {
            return UNKNOWN;
        }
        Builder builder = new Builder(op.method());
        if (op.key().isEmpty()) {
            return builder.defaultKey();
        }
        try {
            SpelNode node = PARSER.parseRaw(op.key()).getAST();
            return builder.append(node, 0) ? builder.key() : UNKNOWN;
        } catch (RuntimeException | StackOverflowError invalid) {
            // Сложное либо некорректное выражение не служит доказательством несовпадения.
            return UNKNOWN;
        }
    }

    public boolean known() {
        return !shape.isEmpty();
    }

    public boolean includes(int index) {
        return bindings.stream().anyMatch(binding -> binding.position() == index);
    }

    public Match compare(CacheKey other) {
        if (!known() || !other.known()) {
            return Match.UNKNOWN;
        }
        if (!shape.equals(other.shape) || bindings.size() != other.bindings.size()) {
            return projected || other.projected ? Match.UNKNOWN : Match.DIFFERENT;
        }
        for (int i = 0; i < bindings.size(); i++) {
            Binding first = bindings.get(i);
            Binding second = other.bindings.get(i);
            if (first.position() != second.position() && !first.name().equals(second.name())) {
                return Match.DIFFERENT;
            }
        }
        return Match.SAME;
    }

    public static String boxed(String raw) {
        String type = raw.replace("java.lang.", "");
        return BOXES.getOrDefault(type, type);
    }

    public static final class Builder {
        private final MethodDeclaration method;
        private final List<Binding> bindings = new ArrayList<>();
        private final StringBuilder form = new StringBuilder();
        private boolean projected;

        private Builder(MethodDeclaration method) {
            this.method = method;
        }

        private CacheKey key() {
            return new CacheKey(form.toString(), List.copyOf(bindings), projected);
        }

        private CacheKey defaultKey() {
            if (method.getParameters().size() == 1) {
                argument(0);
            } else {
                form.append("SimpleKey(");
                for (int i = 0; i < method.getParameters().size(); i++) {
                    argument(i);
                }
                form.append(')');
            }
            return key();
        }

        private boolean append(SpelNode node, int depth) {
            if (depth > MAX_DEPTH) {
                return false;
            }
            if (node instanceof VariableReference variable) {
                return variable(variable);
            }
            if (node instanceof CompoundExpression) {
                return path(node);
            }
            if (node instanceof Literal literal) {
                Object value = literal.getLiteralValue().getValue();
                if (value == null) {
                    return false;
                }
                String text = value.toString();
                form.append(value.getClass().getSimpleName()).append(text.length()).append(':').append(text);
                return true;
            }
            if (!(node instanceof OpPlus || node instanceof InlineList)) {
                return false;
            }
            form.append(node instanceof OpPlus ? "+(" : "list(");
            for (int i = 0; i < node.getChildCount(); i++) {
                if (!append(node.getChild(i), depth + 1)) {
                    return false;
                }
                form.append(',');
            }
            form.append(')');
            return true;
        }

        private boolean path(SpelNode node) {
            if (node.getChildCount() < 2 || !(node.getChild(0) instanceof VariableReference first)) {
                return false;
            }
            int next = 1;
            if (first.toStringAST().equals("#root")) {
                if (!(node.getChild(1) instanceof PropertyOrFieldReference property)) {
                    return false;
                }
                if (property.getName().equals("methodName") && node.getChildCount() == 2) {
                    form.append("method:").append(method.getNameAsString()).append(';');
                    return true;
                }
                if (!property.getName().equals("args") || node.getChildCount() < 3
                        || !(node.getChild(2) instanceof Indexer subscript) || subscript.getChildCount() != 1
                        || !(subscript.getChild(0) instanceof IntLiteral index)
                        || !(index.getLiteralValue().getValue() instanceof Integer position) || !argument(position)) {
                    return false;
                }
                next = 3;
            } else if (!variable(first)) {
                return false;
            }
            for (int i = next; i < node.getChildCount(); i++) {
                if (!(node.getChild(i) instanceof PropertyOrFieldReference property)) {
                    return false;
                }
                projected = true;
                form.append('.').append(property.getName());
            }
            return true;
        }

        private boolean variable(VariableReference reference) {
            String name = reference.toStringAST().substring(1);
            Matcher position = POSITION.matcher(name);
            if (position.matches()) {
                return argument(Integer.parseInt(position.group(1)));
            }
            for (int i = 0; i < method.getParameters().size(); i++) {
                if (method.getParameter(i).getNameAsString().equals(name)) {
                    return argument(i);
                }
            }
            return false;
        }

        private boolean argument(int index) {
            if (index < 0 || index >= method.getParameters().size()) {
                return false;
            }
            Parameter param = method.getParameter(index);
            bindings.add(new Binding(index, param.getNameAsString()));
            form.append("arg(").append(boxed(param.getTypeAsString())).append(')');
            return true;
        }
    }
}
