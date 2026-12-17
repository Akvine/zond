package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Ссылки на параметры в запросах Spring Data и их SpEL-выражениях. */
public record RepositoryBindings(String masked, List<QueryParameters.Token> tokens, Set<String> names,
                                 Set<String> positions) {
    private static final Pattern EXPRESSION = Pattern.compile("[:?][#$]\\{");
    private static final Pattern EXPRESSION_REFERENCE = Pattern.compile("#([\\p{L}_$][\\p{L}\\d_$]*)|\\[(\\d+)\\]");
    private static final Pattern NUMBER = Pattern.compile("\\?(\\d+)");

    public static RepositoryBindings parse(String query) {
        QueryParameters parameters = QueryParameters.parse(query);
        Matcher expression = EXPRESSION.matcher(parameters.masked());
        if (!expression.find()) {
            return new RepositoryBindings(parameters.masked(), parameters.tokens(), Set.of(), Set.of());
        }
        List<QueryParameters.Token> tokens = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        Set<String> positions = new LinkedHashSet<>();
        int nextToken = 0;
        int end;
        do {
            end = expressionEnd(parameters.masked(), expression.end());
            Matcher reference = EXPRESSION_REFERENCE.matcher(parameters.masked()).region(expression.end(), end);
            while (reference.find()) {
                if (reference.group(1) != null) {
                    names.add(reference.group(1));
                } else {
                    positions.add(reference.group(2));
                }
            }
            // Внутри SpEL двоеточие относится к тернарному оператору или литералу Map.
            while (nextToken < parameters.tokens().size() && parameters.tokens().get(nextToken).offset() < end) {
                QueryParameters.Token token = parameters.tokens().get(nextToken++);
                if (token.offset() < expression.start()) {
                    tokens.add(token);
                }
            }
        } while (expression.find(end));
        tokens.addAll(parameters.tokens().subList(nextToken, parameters.tokens().size()));
        return new RepositoryBindings(parameters.masked(), List.copyOf(tokens), names, positions);
    }

    public static int expressionEnd(String text, int start) {
        int depth = 1;
        for (int index = start; index < text.length(); index++) {
            char current = text.charAt(index);
            if (current == '{') {
                depth++;
            } else if (current == '}' && --depth == 0) {
                return index + 1;
            }
        }
        return text.length();
    }

    public boolean references(String name, int position) {
        return names.contains(name) || positions.contains(Integer.toString(position));
    }

    public boolean containsZero() {
        return tokens.stream().anyMatch(token -> token.value().equals("?0"));
    }

    public boolean mixesNamedAndPositional() {
        return tokens.stream().anyMatch(token -> token.value().startsWith(":"))
                && tokens.stream().anyMatch(token -> token.value().startsWith("?") && token.value().length() > 1);
    }

    public static boolean isJpa(MethodDeclaration method) {
        return method.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(type -> type.getExtendedTypes().stream()
                        .anyMatch(parent -> parent.getNameAsString().equals("JpaRepository")))
                .isPresent()
                || method.findCompilationUnit().filter(unit -> unit.getImports().stream()
                        .anyMatch(item -> item.getNameAsString().startsWith("org.springframework.data.jpa.repository.")))
                .isPresent();
    }

    public static int index(String token, int first) {
        try {
            return Integer.parseInt(token, 1, token.length(), 10) - first;
        } catch (NumberFormatException tooLarge) {
            return -1;
        }
    }

    public static void documentProblems(String text, int size, Set<String> problems) {
        Matcher positional = NUMBER.matcher(text);
        // Параметры могут стоять внутри строк JSON.
        while (positional.find()) {
            int index = index(positional.group(), 0);
            if (index < 0 || index >= size) {
                problems.add(invalidNumber(positional.group(), size));
            }
        }
    }

    public static String invalidNumber(String token, int size) {
        return "параметра '" + token + "' нет. У метода " + size + " параметров для подстановки";
    }
}
