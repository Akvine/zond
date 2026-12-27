package ru.akvine.zond.rules;

import ru.akvine.zond.rules.examples.RuleExample;
import ru.akvine.zond.rules.examples.RuleExamples;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Создаёт локальный HTML-справочник из тех же файлов, с которыми работает RuleExamplesPrecisionTest. */
public final class RuleExamplesReport {
    private RuleExamplesReport() {
    }

    public static void main(String[] args) throws ReflectiveOperationException, IOException {
        if (args.length != 1) {
            throw new IllegalArgumentException("Укажите путь для HTML-справочника");
        }
        Path output = Path.of(args[0]).toAbsolutePath();
        String html = render(TestRuleCatalog.load(), RuleExamples.all());
        Files.createDirectories(output.getParent());
        Files.writeString(output, html, StandardCharsets.UTF_8);
        System.out.println("Zond - " + output.toUri());
    }

    public static String render(List<Rule> rules, List<RuleExample> examples) throws IOException {
        Map<String, Rule> catalog = rules.stream().collect(Collectors.toMap(Rule::code, Function.identity()));
        Set<String> missing = new HashSet<>(catalog.keySet());
        StringBuilder rows = new StringBuilder();
        for (RuleExample example : examples) {
            if (!missing.remove(example.code())) {
                throw new IllegalArgumentException("Неизвестный или повторный пример " + example.code());
            }
            appendRule(rows, catalog.get(example.code()), example);
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Нет примеров для " + missing);
        }
        try (InputStream template = RuleExamplesReport.class.getResourceAsStream("/rules/examples.html")) {
            if (template == null) {
                throw new IOException("Не найден шаблон справочника правил");
            }
            return new String(template.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("{{count}}", Integer.toString(examples.size()))
                    .replace("{{rules}}", rows);
        }
    }

    private static void appendRule(StringBuilder rows, Rule rule, RuleExample example) {
        rows.append("<details id=\"jr-").append(example.number()).append("\"><summary><b>")
                .append(escape(rule.code())).append("</b><span>").append(escape(rule.description()))
                .append("<small>").append(escape(rule.name())).append(" · ").append(rule.errorType())
                .append(" · ").append(rule.errorLevel()).append("</small></span></summary><div class=\"pair\">");
        appendFiles(rows, "Срабатывание", example.before());
        appendFiles(rows, "Контроль", example.after());
        rows.append("</div><a href=\"#jr-").append(example.number()).append("\">Ссылка на пример</a></details>\n");
    }

    private static void appendFiles(StringBuilder rows, String title, Map<String, String> files) {
        rows.append("<section><h2>").append(title).append("</h2>");
        new TreeMap<>(files).forEach((path, body) -> rows.append("<h3>").append(escape(path))
                .append("</h3><pre><code>").append(escape(body)).append("</code></pre>"));
        rows.append("</section>");
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
