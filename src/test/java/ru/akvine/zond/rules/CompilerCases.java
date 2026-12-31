package ru.akvine.zond.rules;

import org.junit.jupiter.api.Assertions;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Независимый эталон для небольших программ, созданных самими тестами. */
public final class CompilerCases {
    private CompilerCases() {
    }

    public static final class Source extends SimpleJavaFileObject {
        private final String content;

        public Source(String path, String content) {
            super(URI.create("string:///" + path), Kind.SOURCE);
            this.content = content;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return content;
        }
    }

    public static Set<String> failed(Path output, int release, Map<String, String> programs) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        Assertions.assertNotNull(compiler);
        Files.createDirectories(output);
        List<Source> files = new ArrayList<>();
        programs.forEach((name, content) -> files.add(new Source(name, content)));
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        List<String> options = List.of("-proc:none", "-g:none", "-implicit:none", "-Xmaxerrs", "5000",
                "-d", output.toString(), "-classpath", output.toString(), "--release", Integer.toString(release));
        Set<String> errors = new HashSet<>();
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            boolean valid = compiler.getTask(null, manager, diagnostics, options, null, files).call();
            for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
                if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                    assertThat(diagnostic.getSource()).as(diagnostic.getCode()).isNotNull();
                    String file = diagnostic.getSource().toUri().getPath().substring(1);
                    assertThat(programs).containsKey(file);
                    errors.add(file);
                }
            }
            assertThat(valid).isEqualTo(errors.isEmpty());
        }
        return errors;
    }
}
