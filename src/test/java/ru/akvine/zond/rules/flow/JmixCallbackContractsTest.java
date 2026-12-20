package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class JmixCallbackContractsTest {
    private Path library;

    @BeforeAll
    public void compileLibrary(@TempDir Path directory) throws IOException {
        List<String> options = new ArrayList<>(List.of("-proc:none", "-d", directory.toString()));
        options.add(source(directory, "Nullable", "package org.jspecify.annotations; public @interface Nullable {}"));
        options.add(source(directory, "Autowired",
                "package org.springframework.beans.factory.annotation; public @interface Autowired {}"));
        options.add(source(directory, "UiController", "package io.jmix.ui.screen; public @interface UiController {}"));
        options.add(source(directory, "Target",
                "package io.jmix.ui.screen; public enum Target { DATA_LOADER, COMPONENT }"));
        options.add(source(directory, "Install", """
                package io.jmix.ui.screen;
                public @interface Install {
                    String to();
                    Target target() default Target.COMPONENT;
                    String subject() default "";
                }
                """));
        options.add(source(directory, "LoadContext", """
                package io.jmix.core;
                public class LoadContext<E> {
                    private Query query;
                    @org.jspecify.annotations.Nullable public Query getQuery() { return query; }
                    public void setQuery(Query value) { query = value; }
                    public void setJoinTransaction(boolean value) {}
                    public static class Query { public int getMaxResults() { return 1; } }
                }
                """));
        options.add(source(directory, "CollectionLoader", """
                package io.jmix.ui.model;
                public interface CollectionLoader<E> {
                    io.jmix.core.LoadContext<E> createLoadContext();
                    class PreLoadEvent {}
                }
                """));
        options.add(source(directory, "InstanceLoader", """
                package io.jmix.ui.model;
                public interface InstanceLoader<E> { io.jmix.core.LoadContext<E> createLoadContext(); }
                """));
        options.add(source(directory, "InputDialogAction", """
                package io.jmix.ui.component.inputdialog;
                public class InputDialogAction {
                    public InputDialogAction(String id) {}
                    public static InputDialogAction action(String id) { return new InputDialogAction(id); }
                    public InputDialogAction withHandler(java.util.function.Consumer<InputDialogActionPerformed> c) {
                        return this;
                    }
                    public InputDialogAction withValidationRequired(boolean value) { return this; }
                    public InputDialogAction withCaption(String value) { return this; }
                    public static class InputDialogActionPerformed {
                        private Dialog dialog;
                        @org.jspecify.annotations.Nullable public Dialog getInputDialog() { return dialog; }
                    }
                    public static class Dialog { public void close() {} }
                }
                """));
        options.add(source(directory, "Dialogs", """
                package io.jmix.ui;
                public interface Dialogs {
                    interface InputDialogBuilder {
                        InputDialogBuilder withActions(io.jmix.ui.component.inputdialog.InputDialogAction... actions);
                    }
                }
                """));
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, options.toArray(String[]::new))).isZero();
        library = directory.resolve("jmix.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(library));
             Stream<Path> classes = Files.walk(directory)) {
            for (Path file : classes.filter(path -> path.toString().endsWith(".class")).toList()) {
                out.putNextEntry(new JarEntry(directory.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, out);
                out.closeEntry();
            }
        }
    }

    private String source(Path directory, String name, String content) throws IOException {
        return Files.writeString(directory.resolve(name + ".java"), content).toString();
    }

    private void assertWarnings(Path directory, String members) throws IOException {
        String program = """
                import java.util.List;
                import io.jmix.ui.screen.*;
                import io.jmix.ui.model.*;
                import io.jmix.core.LoadContext;
                import io.jmix.ui.component.inputdialog.InputDialogAction;
                import io.jmix.ui.Dialogs.InputDialogBuilder;
                import org.springframework.beans.factory.annotation.Autowired;
                @UiController class Controller {
                    @Autowired private CollectionLoader<String> rows;
                """ + members + "}";
        source(directory, "Controller", program);
        SourceFile file = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                .sources().getFirst();
        BytecodeContracts contracts = file.unit().getData(BytecodeContracts.KEY);
        List<String> lines = program.lines().toList();
        List<Integer> warnings = new ArrayList<>();
        for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
            if (Set.of("getQuery", "getInputDialog").contains(call.getNameAsString())) {
                int line = call.getBegin().orElseThrow().line;
                assertThat(contracts.annotations(call).nullable()).as("JAR line %d", line).isTrue();
                boolean risk = lines.get(line - 1).endsWith("// risk");
                assertThat(JmixCallbackContracts.nonNullResult(call)).as("line %d: %s", line, lines.get(line - 1))
                        .isEqualTo(!risk);
                if (risk) {
                    warnings.add(line);
                }
            }
        }
        assertThat(FlowAnalysis.of(List.of(file)).findings(Set.of(FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE)))
                .extracting(issue -> issue.finding().node().getBegin().orElseThrow().line)
                .containsExactlyInAnyOrderElementsOf(warnings);
    }

    @Test
    public void onlyInjectedCollectionLoaderDelegateCreatesQuery(@TempDir Path directory) throws IOException {
        assertWarnings(directory, """
                @Install(to = "rows", target = Target.DATA_LOADER)
                private List<String> load(LoadContext<String> ctx) {
                    ctx.getQuery().getMaxResults();
                    return List.of();
                }
                @Autowired private InstanceLoader<String> single;
                @Install(to = "single", target = Target.DATA_LOADER)
                private List<String> singleRow(LoadContext<String> ctx) {
                    ctx.getQuery().getMaxResults(); // risk
                    return List.of();
                }
                @Install(to = "rows", target = Target.COMPONENT)
                private List<String> component(LoadContext<String> ctx) {
                    ctx.getQuery().getMaxResults(); // risk
                    return List.of();
                }
                """);
    }

    @Test
    public void helperChecksAllCallersIncludingInnerClasses(@TempDir Path directory) throws IOException {
        assertWarnings(directory, """
                @Install(to = "rows", target = Target.DATA_LOADER, subject = "loadDelegate")
                private List<String> load(LoadContext<String> ctx) {
                    ctx.setJoinTransaction(false);
                    return select(ctx);
                }
                class BackgroundTask {
                    void run() {
                        LoadContext<String> ctx = rows.createLoadContext();
                        select(ctx);
                    }
                }
                private List<String> select(LoadContext<String> ctx) {
                    ctx.getQuery().getMaxResults();
                    return List.of();
                }
                private void unsafe(LoadContext<String> ctx) {
                    ctx.getQuery().getMaxResults(); // risk
                }
                void run(LoadContext<String> other) {
                    LoadContext<String> valid = rows.createLoadContext();
                    unsafe(valid);
                    unsafe(other);
                }
                """);
    }

    @Test
    public void mutationAliasOrManualCallInvalidatesDelegateGuarantee(@TempDir Path directory) throws IOException {
        assertWarnings(directory, """
                @Install(to = "rows", target = Target.DATA_LOADER)
                private List<String> load(LoadContext<String> ctx) {
                    ctx.setQuery(null);
                    ctx.getQuery().getMaxResults(); // risk
                    return List.of();
                }
                @Install(to = "rows", target = Target.DATA_LOADER)
                private List<String> direct(LoadContext<String> ctx) {
                    ctx.getQuery().getMaxResults(); // risk
                    return List.of();
                }
                void run(LoadContext<String> unknown) {
                    direct(unknown);
                    LoadContext<String> ctx = rows.createLoadContext();
                    LoadContext<String> alias = ctx;
                    alias.setQuery(null);
                    ctx.getQuery().getMaxResults(); // risk
                }
                """);
    }

    @Test
    public void preLoadListenerCouldClearQuery(@TempDir Path directory) throws IOException {
        assertWarnings(directory, """
                @Install(to = "rows", target = Target.DATA_LOADER)
                private List<String> load(LoadContext<String> ctx) {
                    ctx.getQuery().getMaxResults(); // risk
                    return List.of();
                }
                void before(CollectionLoader.PreLoadEvent event) {}
                """);
    }

    @Test
    public void reassignedLoaderAndMethodReferenceRemainNullable(@TempDir Path directory) throws IOException {
        assertWarnings(directory, """
                @Autowired private CollectionLoader<String> other;
                @Install(to = "rows", target = Target.DATA_LOADER)
                private List<String> load(LoadContext<String> ctx) {
                    ctx.getQuery().getMaxResults(); // risk
                    return List.of();
                }
                @Install(to = "other", target = Target.DATA_LOADER)
                private List<String> fromOther(LoadContext<String> ctx) {
                    ctx.getQuery().getMaxResults(); // risk
                    return List.of();
                }
                void run(CollectionLoader<String> replacement) {
                    this.rows = replacement;
                    java.util.function.Function<LoadContext<String>, List<String>> escaped = this::fromOther;
                }
                """);
    }

    @Test
    public void validationMustBeEnabledForTheEntireActionChain(@TempDir Path directory) throws IOException {
        assertWarnings(directory, """
                void build(InputDialogBuilder builder, boolean flag) {
                    builder.withActions(new InputDialogAction("ok").withCaption("ok")
                            .withHandler(e -> e.getInputDialog().close()));
                    builder.withActions(InputDialogAction.action("skip").withValidationRequired(false)
                            .withHandler(e -> e.getInputDialog().close())); // risk
                    builder.withActions(InputDialogAction.action("later")
                            .withHandler(e -> e.getInputDialog().close()) // risk
                            .withValidationRequired(false));
                    builder.withActions(InputDialogAction.action("flag").withValidationRequired(flag)
                            .withHandler(e -> e.getInputDialog().close())); // risk
                    InputDialogAction leaked = InputDialogAction.action("leak")
                            .withHandler(e -> e.getInputDialog().close()); // risk
                    leaked.withValidationRequired(false);
                }
                """);
    }

    @Test
    public void privateFactoriesAndEventConsumersRequireAllCallers(@TempDir Path directory) throws IOException {
        assertWarnings(directory, """
                void build(InputDialogBuilder builder) {
                    builder.withActions(create(), InputDialogAction.action("ok").withHandler(e -> finish(e)));
                }
                private InputDialogAction create() {
                    return InputDialogAction.action("cancel").withValidationRequired(true)
                            .withHandler(e -> { e.getInputDialog().close(); });
                }
                private void finish(InputDialogAction.InputDialogActionPerformed event) {
                    event.getInputDialog().close();
                }
                void other(InputDialogAction.InputDialogActionPerformed event) {
                    event.getInputDialog().close(); // risk
                }
                """);
    }

    @Test
    public void eventOrActionFromAnotherSourceInvalidatesContract(@TempDir Path directory) throws IOException {
        assertWarnings(directory, """
                void build(InputDialogBuilder builder, InputDialogAction.InputDialogActionPerformed other) {
                    builder.withActions(create(), InputDialogAction.action("ok").withHandler(e -> finish(e)));
                    finish(other);
                    create().withValidationRequired(false);
                }
                private InputDialogAction create() {
                    return InputDialogAction.action("cancel")
                            .withHandler(e -> e.getInputDialog().close()); // risk
                }
                private void finish(InputDialogAction.InputDialogActionPerformed event) {
                    event.getInputDialog().close(); // risk
                }
                """);
    }
}
