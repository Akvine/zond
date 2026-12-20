package ru.akvine.zond.loaders;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Учитывает явный bomVersion расширения Jmix, в том числе в общих настройках Gradle. */
public final class JmixBom {
    // Пропускаем комментарии и строки целиком, чтобы скобки и примеры конфигурации в них не меняли область.
    private static final Pattern TOKENS = Pattern.compile(
            "//[^\\r\\n]*|/\\*.*?\\*/|\"\"\".*?\"\"\"|'''.*?'''"
                    + "|(?<![\\w$.])(?:(?<owner>jmix)\\s*\\.\\s*)?(?<property>bomVersion)\\s*=(?!=)\\s*"
                    + "(?:['\"](?<version>[\\w.+${}-]+)['\"](?=\\h*(?:[;}\\r\\n]|//|$)))?"
                    + "|(?<![\\w$.])(?<scope>subprojects|allprojects|jmix)\\s*\\{|[{}]"
                    + "|'(?:\\\\.|[^'\\\\])*+'|\"(?:\\\\.|[^\"\\\\])*+\"",
            Pattern.DOTALL);

    public enum Scope {
        PROJECT,
        JMIX,
        NESTED_PROJECT,
        NESTED_JMIX,
        OTHER
    }

    private JmixBom() {
    }

    public static Optional<String> version(String script, boolean inherited) {
        if (!script.contains("bomVersion") || !script.contains("jmix")) {
            return Optional.empty();
        }
        Deque<Scope> scopes = new ArrayDeque<>();
        scopes.push(inherited ? Scope.OTHER : Scope.PROJECT);
        Matcher token = TOKENS.matcher(script);
        String version = null;
        while (token.find()) {
            if (token.group("property") != null) {
                boolean qualified = token.group("owner") != null;
                // Вложенный блок может выполняться условно или позже основной конфигурации.
                // Пустая строка запрещает использовать также и унаследованную версию как точную.
                if (scopes.peek() == Scope.NESTED_JMIX || qualified && scopes.peek() == Scope.NESTED_PROJECT) {
                    return Optional.of("");
                }
                if (scopes.peek() == (qualified ? Scope.PROJECT : Scope.JMIX)) {
                    String value = token.group("version");
                    // Свой скрипт переопределяет общую версию даже при вычисляемом значении.
                    if (value == null || version != null && !version.equals(value)) {
                        return Optional.of("");
                    }
                    version = value;
                }
            } else if (token.group("scope") != null || token.group().equals("{")) {
                scopes.push(nestedScope(scopes, token.group("scope"), inherited));
            } else if (token.group().equals("}") && scopes.size() > 1) {
                scopes.pop();
            }
        }
        return Optional.ofNullable(version);
    }

    private static Scope nestedScope(Deque<Scope> scopes, String name, boolean inherited) {
        if ("subprojects".equals(name) || "allprojects".equals(name)) {
            if (!inherited && "subprojects".equals(name)) {
                return Scope.OTHER;
            }
            return scopes.size() == 1 ? Scope.PROJECT : Scope.NESTED_PROJECT;
        }
        return switch (scopes.peek()) {
            case PROJECT -> "jmix".equals(name) ? Scope.JMIX : Scope.NESTED_PROJECT;
            case NESTED_PROJECT -> "jmix".equals(name) ? Scope.NESTED_JMIX : Scope.NESTED_PROJECT;
            case JMIX, NESTED_JMIX -> Scope.NESTED_JMIX;
            case OTHER -> Scope.OTHER;
        };
    }
}
