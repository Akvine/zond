package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.AssertStmt;
import ru.akvine.zond.rules.support.privacy.DiagnosticSinks;

import java.beans.Introspector;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Сохраняет только имена объявлений проекта, встретившиеся в потенциально исполняемых строках. */
public final class UsageText {
    private static final Pattern WORD = Pattern.compile("\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*+");
    private static final Set<String> METADATA = Set.of("SuppressWarnings", "Deprecated", "DisplayName",
            "SerialName", "Param", "RequestParam", "PathVariable", "JsonProperty", "Column", "Table", "Header");
    private static final Set<String> DOCUMENTATION = Set.of("Schema", "Operation", "ApiModelProperty", "ApiOperation");
    private static final Set<String> CONSOLE = Set.of("print", "println", "printf", "format", "append");
    private static final Set<String> JUL = Set.of("log", "info", "warning", "severe", "fine", "finer", "finest");

    private final Set<String> types;
    private final Set<String> methods;
    private final Set<String> beans = new HashSet<>();
    private final Set<String> known = new HashSet<>();
    private final Set<String> production = new HashSet<>();
    private final Map<String, Set<String>> owners = new HashMap<>();
    private final int longest;

    public UsageText(Set<String> types, Set<String> methods, List<TypeDeclaration<?>> declarations) {
        this.types = types;
        this.methods = methods;
        int maximum = 0;
        for (TypeDeclaration<?> type : declarations) {
            String name = type.getNameAsString();
            maximum = Math.max(maximum, name.length());
            if (!type.getAnnotations().isEmpty()) {
                beans.add(Introspector.decapitalize(name));
            }
        }
        for (String method : methods) {
            maximum = Math.max(maximum, method.length());
        }
        longest = maximum;
    }

    public boolean contains(String name, boolean productionOnly) {
        return (productionOnly ? production : known).contains(name);
    }

    public boolean outside(TypeDeclaration<?> type) {
        Set<String> users = owners.get(type.getNameAsString());
        if (users == null || users.isEmpty()) {
            return false;
        }
        return users.size() > 1 || !users.contains(outermost(type.getName()));
    }

    public void add(String text, Node site, boolean inProduction) {
        Matcher matcher = WORD.matcher(text);
        String owner = null;
        while (matcher.find()) {
            if (matcher.end() - matcher.start() > longest) {
                continue;
            }
            String word = matcher.group();
            if (inProduction && owner == null && types.contains(word)) {
                owner = outermost(site);
            }
            register(word, owner, inProduction);
        }
    }

    public void register(String word, String owner, boolean inProduction) {
        if (!methods.contains(word) && !types.contains(word) && !beans.contains(word)) {
            return;
        }
        known.add(word);
        if (inProduction) {
            production.add(word);
            if (owner != null && types.contains(word)) {
                owners.computeIfAbsent(word, ignored -> new HashSet<>()).add(owner);
            }
        }
    }

    public static String outermost(Node site) {
        String name = "";
        for (Node node = site.getParentNode().orElse(null); node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof TypeDeclaration<?> type) {
                name = type.getNameAsString();
            }
        }
        return name;
    }

    /** Шаблон может быть минифицирован в одну строку. Размер буфера от размера файла не зависит. */
    public void read(Path file) {
        try (Reader reader = new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8)) {
            read(reader);
        } catch (IOException ignored) {
            // Отсутствие одного шаблона не влияет на обработку остальных.
        }
    }

    public void read(Reader reader) throws IOException {
        char[] buffer = new char[8192];
        StringBuilder token = new StringBuilder();
        int count;
        while ((count = reader.read(buffer)) != -1) {
            for (int i = 0; i < count; i++) {
                char c = buffer[i];
                if (token.isEmpty() ? Character.isJavaIdentifierStart(c) : Character.isJavaIdentifierPart(c)) {
                    if (token.length() <= longest) {
                        token.append(c);
                    }
                } else if (!token.isEmpty()) {
                    accept(token);
                }
            }
        }
        if (!token.isEmpty()) {
            accept(token);
        }
    }

    public void accept(StringBuilder token) {
        if (token.length() <= longest) {
            register(token.toString(), "", true);
        }
        token.setLength(0);
    }

    /** Содержимое диагностического сообщения не является ссылкой. Вложенный вызов рефлексии разбирается отдельно. */
    public static boolean diagnostic(Node literal) {
        Node part = literal;
        for (int depth = 0; depth < 24; depth++) {
            Node parent = part.getParentNode().orElse(null);
            if (parent instanceof EnclosedExpr || parent instanceof MemberValuePair
                    || parent instanceof ArrayInitializerExpr
                    || parent instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
                part = parent;
                continue;
            }
            if (parent instanceof AnnotationExpr annotation) {
                if (part instanceof MemberValuePair pair && pair.getNameAsString().equals("defaultValue")) {
                    // Spring может вычислить значение через SpEL, в том числе вызвать метод бина.
                    return false;
                }
                String name = annotation.getName().getIdentifier();
                return METADATA.contains(name) || DOCUMENTATION.contains(name)
                        && part instanceof MemberValuePair pair
                        && Set.of("description", "summary", "example", "notes", "title").contains(pair.getNameAsString());
            }
            if (parent instanceof AssertStmt assertion) {
                return assertion.getMessage().orElse(null) == part;
            }
            if (parent instanceof ObjectCreationExpr creation) {
                return creation.getArguments().getFirst().orElse(null) == part
                        && DiagnosticSinks.standardMessage(creation);
            }
            if (!(parent instanceof MethodCallExpr call)) {
                return false;
            }
            String name = call.getNameAsString();
            if (name.equals("format") && LibrarySymbols.on(call, "java.lang.String")
                    || name.equals("formatted") && call.getScope().orElse(null) == part) {
                part = parent;
                continue;
            }
            return Loggers.isLogCall(call) || CONSOLE.contains(name) && call.getScope().filter(DiagnosticSinks::console).isPresent()
                    || JUL.contains(name) && call.getScope().filter(DiagnosticSinks::jul).isPresent()
                    || name.equals("requireNonNull") && call.getArguments().size() == 2 && call.getArgument(1) == part
                    && LibrarySymbols.on(call, "java.util.Objects");
        }
        return false;
    }
}
