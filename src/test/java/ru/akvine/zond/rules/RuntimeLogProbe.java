package ru.akvine.zond.rules;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import javax.tools.ToolProvider;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Выполняет только небольшие синтетические программы этого набора тестов с локальным appender. */
public final class RuntimeLogProbe {
    public interface Invocation {
        public void run(Class<?> type, Logger logger) throws Exception;
    }

    private RuntimeLogProbe() {
    }

    public static String location(Class<?> type) throws java.net.URISyntaxException {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    public static List<ILoggingEvent> execute(Path folder, String source, Invocation invocation) throws Exception {
        return execute(folder, source, invocation, false);
    }

    public static List<ILoggingEvent> execute(Path folder, String source, Invocation invocation,
                                              boolean formatImmediately, Class<?>... dependencies) throws Exception {
        return execute(folder, source, invocation, formatImmediately, List.of("-proc:none"), dependencies);
    }

    public static List<ILoggingEvent> execute(Path folder, String source, Invocation invocation,
                                              boolean formatImmediately, List<String> processing,
                                              Class<?>... dependencies) throws Exception {
        Path program = Files.writeString(folder.resolve("DisclosureProbe.java"), source);
        Set<String> classpath = new LinkedHashSet<>();
        classpath.add(location(org.slf4j.Logger.class));
        for (Class<?> dependency : dependencies) {
            classpath.add(location(dependency));
        }
        List<String> options = new ArrayList<>(processing);
        options.addAll(List.of("-encoding", "UTF-8", "-cp", String.join(File.pathSeparator, classpath),
                "-d", folder.toString(), program.toString()));
        int result = ToolProvider.getSystemJavaCompiler().run(null, null, null, options.toArray(String[]::new));
        assertThat(result).isZero();
        LoggerContext context = new LoggerContext();
        ListAppender<ILoggingEvent> sink = new ListAppender<>() {
            @Override
            public void append(ILoggingEvent event) {
                if (formatImmediately) {
                    event.getFormattedMessage();
                }
                super.append(event);
            }
        };
        sink.setContext(context);
        context.start();
        sink.start();
        try (URLClassLoader loader = new URLClassLoader(new URL[]{folder.toUri().toURL()}, RuntimeLogProbe.class.getClassLoader())) {
            Logger logger = context.getLogger("local.oracle");
            logger.setAdditive(false);
            logger.addAppender(sink);
            Class<?> type = loader.loadClass("DisclosureProbe");
            invocation.run(type, logger);
            return List.copyOf(sink.list);
        } finally {
            sink.stop();
            context.stop();
        }
    }
}
