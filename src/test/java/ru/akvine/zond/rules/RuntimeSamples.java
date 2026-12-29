package ru.akvine.zond.rules;

import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Пакетная компиляция синтетических примеров из тестов без процессоров аннотаций. */
public final class RuntimeSamples {
    private RuntimeSamples() {
    }

    public static URLClassLoader compile(Path root, Map<String, String> samples, Class<?>... dependencies) throws IOException {
        List<String> options = new ArrayList<>(List.of("-proc:none", "-g:none", "-encoding", "UTF-8", "-d", root.toString()));
        if (dependencies.length > 0) {
            Set<String> classpath = new LinkedHashSet<>();
            for (Class<?> dependency : dependencies) {
                URL url = dependency.getProtectionDomain().getCodeSource().getLocation();
                classpath.add(Path.of(URI.create(url.toExternalForm())).toString());
            }
            options.addAll(List.of("-cp", String.join(File.pathSeparator, classpath)));
        }
        for (Map.Entry<String, String> item : samples.entrySet()) {
            Path file = root.resolve(item.getKey()).normalize();
            assertThat(file.startsWith(root)).as(item.getKey()).isTrue();
            Files.createDirectories(file.getParent());
            Files.writeString(file, item.getValue());
            options.add(file.toString());
        }
        int status = ToolProvider.getSystemJavaCompiler().run(null, null, null, options.toArray(String[]::new));
        assertThat(status).isZero();
        return new URLClassLoader(new URL[]{root.toUri().toURL()}, RuntimeSamples.class.getClassLoader());
    }
}
