package ru.akvine.zond.rules.support.protobuf;

import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.support.protobuf.ProtoTokens.Token;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;

/** Разбирает объявления схемы одним проходом. Вложенность ограничена и хранится в явном стеке. */
public final class ProtoParser {
    private static final int MAX_DEPTH = 100;
    private static final int MAX_STATEMENT = 1024;
    private static final int MAX_QUALIFIED_NAME = 2048;
    private static final Set<String> LABELS = Set.of("optional", "required", "repeated");

    public enum Kind {
        ROOT, MESSAGE, ENUM, ONEOF, SERVICE, IGNORED
    }

    public record Scope(Kind kind, String name, ProtoDocument.Builder schema) {
    }

    private final ProtoTokens input;
    private final List<ProtoDocument.Schema> schemas = new ArrayList<>();
    private final List<ProtoDocument.Rpc> methods = new ArrayList<>();
    private final Deque<Scope> scopes = new ArrayDeque<>();
    private final List<Token> tokens = new ArrayList<>();
    private String syntax = "proto2";
    private String namespace = "";
    private String javaPackage;
    private boolean valid = true;

    private ProtoParser(TextFile file) {
        input = new ProtoTokens(file.lines());
        scopes.push(new Scope(Kind.ROOT, "", null));
    }

    public static ProtoDocument parse(TextFile file) {
        return new ProtoParser(file).document(file);
    }

    private ProtoDocument document(TextFile file) {
        Token token;
        int options = 0;
        while ((token = input.next()) != null) {
            if (token.is("[")) {
                options++;
            } else if (token.is("]") && options > 0) {
                options--;
            } else if (options > 0) {
                continue;
            } else if (token.is("{")) {
                if (scopes.size() > MAX_DEPTH) {
                    valid = false;
                    break;
                }
                scopes.push(open(scopes.getFirst()));
                tokens.clear();
            } else if (token.is("}")) {
                close();
                tokens.clear();
            } else if (token.is(";")) {
                if (!tokens.isEmpty()) {
                    statement(scopes.getFirst());
                }
                tokens.clear();
            } else if (tokens.size() < MAX_STATEMENT) {
                tokens.add(token);
            } else {
                valid = false;
            }
        }
        boolean complete = valid && input.complete() && scopes.size() == 1 && tokens.isEmpty() && options == 0;
        return new ProtoDocument(file.path(), syntax, namespace, javaPackage == null ? namespace : javaPackage,
                schemas, methods, complete);
    }

    private Scope open(Scope parent) {
        if (parent.kind() == Kind.ROOT || parent.kind() == Kind.MESSAGE) {
            if ((is(0, "message") || is(0, "enum")) && identifier(1)) {
                boolean enumeration = is(0, "enum");
                String name = parent.name().isEmpty() ? text(1) : parent.name() + "." + text(1);
                if (name.length() <= MAX_QUALIFIED_NAME) {
                    return new Scope(enumeration ? Kind.ENUM : Kind.MESSAGE, name,
                            new ProtoDocument.Builder(name, line(), enumeration));
                }
                valid = false;
            }
        }
        if (parent.kind() == Kind.MESSAGE && is(0, "oneof") && identifier(1)) {
            return new Scope(Kind.ONEOF, text(1), parent.schema());
        }
        if (parent.kind() == Kind.ROOT && is(0, "service") && identifier(1)) {
            return new Scope(Kind.SERVICE, text(1), null);
        }
        if (parent.kind() == Kind.SERVICE && is(0, "rpc")) {
            rpc(parent.name());
        }
        return new Scope(Kind.IGNORED, "", null);
    }

    private void close() {
        if (scopes.size() == 1) {
            valid = false;
            return;
        }
        Scope finished = scopes.pop();
        if (finished.kind() == Kind.MESSAGE || finished.kind() == Kind.ENUM) {
            if (!tokens.isEmpty()) {
                valid = false;
            }
            schemas.add(finished.schema().build());
        }
    }

    private void statement(Scope parent) {
        switch (parent.kind()) {
            case ROOT -> header();
            case SERVICE -> rpc(parent.name());
            case MESSAGE, ENUM, ONEOF -> member(parent);
            case IGNORED -> { }
        }
    }

    private void header() {
        if (is(0, "package")) {
            namespace = join(1, tokens.size());
        } else if (is(0, "syntax") && is(1, "=") && tokens.size() == 3) {
            syntax = text(2);
        } else if (is(0, "edition")) {
            syntax = "edition";
        } else if (is(0, "option") && is(1, "java_package") && is(2, "=") && tokens.size() == 4) {
            javaPackage = text(3);
        }
    }

    private void rpc(String service) {
        if (!is(0, "rpc") || !identifier(1) || !is(2, "(")) {
            return;
        }
        int returns = find("returns", 3);
        if (returns >= 0 && is(returns + 1, "(")) {
            methods.add(new ProtoDocument.Rpc(service, text(1), is(3, "stream"), is(returns + 2, "stream"), line()));
        }
    }

    private void member(Scope scope) {
        ProtoDocument.Builder owner = scope.schema();
        if (is(0, "option")) {
            if (owner.enumeration() && is(1, "allow_alias") && is(2, "=")) {
                owner.allowAlias(is(3, "true"));
            }
            return;
        }
        if (is(0, "reserved")) {
            reserve(owner);
            return;
        }
        if (is(0, "extensions") || !identifier(0) && !is(0, ".")) {
            return;
        }
        int separator = find("=", 1);
        if (separator <= 0 || !identifier(separator - 1)) {
            valid = false;
            return;
        }
        int start = owner.enumeration() || !LABELS.contains(text(0)) ? 0 : 1;
        if (owner.enumeration() ? separator != 1 : separator < start + 2) {
            valid = false;
            return;
        }
        Long number = numeric(separator + 1);
        if (number == null) {
            valid = false;
            return;
        }
        String type = join(start, separator - 1);
        String label = scope.kind() == Kind.ONEOF ? "oneof:" + scope.name() : start == 0 ? "" : text(0);
        owner.add(new ProtoDocument.Member(text(separator - 1), number, type, label, tokens.get(separator - 1).line()));
    }

    private void reserve(ProtoDocument.Builder owner) {
        int position = 1;
        while (position < tokens.size()) {
            if (tokens.get(position).quoted() || syntax.equals("edition") && identifier(position)) {
                owner.reserve(text(position++));
            } else {
                Long first = numeric(position);
                if (first == null) {
                    valid = false;
                    return;
                }
                position += is(position, "-") ? 2 : 1;
                long last = first;
                if (is(position, "to")) {
                    position++;
                    if (is(position, "max")) {
                        last = Long.MAX_VALUE;
                        position++;
                    } else {
                        Long end = numeric(position);
                        if (end == null) {
                            valid = false;
                            return;
                        }
                        last = end;
                        position += is(position, "-") ? 2 : 1;
                    }
                }
                owner.reserve(first, last);
            }
            if (position < tokens.size() && !is(position++, ",")) {
                valid = false;
                return;
            }
        }
    }

    private Long numeric(int position) {
        boolean negative = is(position, "-");
        int index = negative ? position + 1 : position;
        if (index >= tokens.size() || tokens.get(index).quoted()) {
            return null;
        }
        try {
            long value = Long.decode(text(index));
            return negative ? -value : value;
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private boolean identifier(int index) {
        return index >= 0 && index < tokens.size() && tokens.get(index).identifier();
    }

    private int find(String value, int start) {
        for (int index = start; index < tokens.size(); index++) {
            if (is(index, value)) {
                return index;
            }
        }
        return -1;
    }

    private boolean is(int index, String value) {
        return index >= 0 && index < tokens.size() && tokens.get(index).is(value);
    }

    private String text(int index) {
        return tokens.get(index).text();
    }

    private int line() {
        return tokens.getFirst().line();
    }

    private String join(int from, int to) {
        StringBuilder text = new StringBuilder();
        for (int index = from; index < to; index++) {
            text.append(tokens.get(index).text());
            if (text.length() > MAX_QUALIFIED_NAME) {
                valid = false;
                return "";
            }
        }
        return text.toString();
    }
}
