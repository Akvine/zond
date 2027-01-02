package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.loaders.JmixScreenDescriptors;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Nodes;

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
public abstract class JmixScreenFixture {
    private Path library;

    @BeforeAll
    public void compileLibrary(@TempDir Path directory) throws IOException {
        List<String> options = new ArrayList<>(List.of("-proc:none", "-d", directory.toString()));
        options.add(source(directory, "Nullable", "package org.jspecify.annotations; public @interface Nullable {}"));
        options.add(source(directory, "Autowired",
                "package org.springframework.beans.factory.annotation; public @interface Autowired {}"));
        options.add(source(directory, "UiController", "package io.jmix.ui.screen; public @interface UiController {}"));
        options.add(source(directory, "UiDescriptor", """
                package io.jmix.ui.screen;
                public @interface UiDescriptor { String value(); }
                """));
        options.add(source(directory, "EditedEntityContainer", """
                package io.jmix.ui.screen;
                public @interface EditedEntityContainer { String value(); }
                """));
        options.add(source(directory, "StandardEditor", """
                package io.jmix.ui.screen;
                public class StandardEditor<T> { public T getEditedEntity() { throw new UnsupportedOperationException(); } }
                """));
        options.add(source(directory, "Subscribe", """
                package io.jmix.ui.screen;
                public @interface Subscribe {
                    String value() default "";
                    Target target() default Target.COMPONENT;
                    String id() default "";
                }
                """));
        options.add(source(directory, "Action", """
                package io.jmix.ui.action;
                public interface Action {
                    public static class ActionPerformedEvent {}
                    public void actionPerform(Object target);
                }
                """));
        options.add(source(directory, "CollectionContainer", """
                package io.jmix.ui.model;
                public interface CollectionContainer<E> {
                    @org.jspecify.annotations.Nullable CollectionLoader<E> getLoader();
                    java.util.List<E> getItems();
                }
                """));
        options.add(source(directory, "DataManager", """
                package io.jmix.core;
                public interface DataManager { <T> T create(Class<T> type); }
                """));
        options.add(source(directory, "DataGrid", """
                package io.jmix.ui.component;
                import org.jspecify.annotations.Nullable;
                public interface DataGrid<E> {
                    @Nullable E getSingleSelected();
                    java.util.Set<E> getSelected();
                    @Nullable String getColumn(String id);
                    void addColumn(String id, Object description);
                    void deselectAll();
                    void removeColumn(String id);
                    void removeHeaderRow(int index);
                    @Nullable HeaderRow getHeaderRow(int index);
                    @Nullable HeaderRow getDefaultHeaderRow();
                    public interface HeaderRow {
                        @Nullable String getCell(String id);
                    }
                }
                """));
        options.add(source(directory, "TabSheet", """
                package io.jmix.ui.component;
                import org.jspecify.annotations.Nullable;
                public interface TabSheet {
                    @Nullable String getTab(String name);
                    void removeTab(String name);
                }
                """));
        options.add(source(directory, "EventListener",
                "package org.springframework.context.event; public @interface EventListener {}"));
        options.add(source(directory, "Column",
                "package jakarta.persistence; public @interface Column { boolean nullable() default true; }"));
        options.add(source(directory, "NotNull",
                "package jakarta.validation.constraints; public @interface NotNull {}"));
        options.add(source(directory, "ExternalRecord", """
                package ext;
                public class ExternalRecord {
                    @jakarta.persistence.Column(nullable = false) @jakarta.validation.constraints.NotNull
                    private String code;
                    @jakarta.persistence.Column private String hint;
                }
                """));
        options.add(source(directory, "EntityChangedEvent", """
                package io.jmix.core.event;
                public interface EntityChangedEvent<T> {
                    public enum Type { CREATED, UPDATED, DELETED }
                    Type getType();
                    AttributeChanges getChanges();
                }
                """));
        options.add(source(directory, "AttributeChanges", """
                package io.jmix.core.event;
                public interface AttributeChanges {
                    @org.jspecify.annotations.Nullable <T> T getOldValue(String attribute);
                }
                """));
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
                    void load();
                    class PreLoadEvent {}
                }
                """));
        options.add(source(directory, "HasValue", """
                package io.jmix.ui.component;
                import org.jspecify.annotations.Nullable;
                public interface HasValue<T> {
                    @Nullable T getValue();
                    void setValue(T value);
                    public interface ValueChangeEvent<T> { @Nullable T getValue(); }
                }
                """));
        options.add(source(directory, "Field", """
                package io.jmix.ui.component;
                public interface Field<T> extends HasValue<T> {
                    void setRequired(boolean state);
                    void setEnabled(boolean state);
                    void setEditable(boolean state);
                    void addValueChangeListener(java.util.function.Consumer<HasValue.ValueChangeEvent<T>> listener);
                    void setNullOptionVisible(boolean state);
                }
                """));
        options.add(source(directory, "ScreenValidation", """
                package io.jmix.ui.screen;
                public interface ScreenValidation {
                    java.util.List<String> validateUiComponents(java.util.Collection<?> controls);
                }
                """));
        options.add(source(directory, "BeforeShowEvent",
                "package io.jmix.ui.screen; public class BeforeShowEvent {}"));
        options.add(source(directory, "AfterShowEvent",
                "package io.jmix.ui.screen; public class AfterShowEvent {}"));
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

    public List<String> screen(Path directory, String xml, String members, FlowAnalysis.Kind kind) throws IOException {
        return screen(directory, xml, "public class Controller", members, kind);
    }

    public List<String> screen(Path directory, String xml, String declaration, String members, FlowAnalysis.Kind kind)
            throws IOException {
        Path sources = Files.createDirectories(directory.resolve("src/main/java/example"));
        Path resources = Files.createDirectories(directory.resolve("src/main/resources/example"));
        String program = """
                package example;
                import org.springframework.context.event.EventListener;
                import io.jmix.core.event.EntityChangedEvent;
                import io.jmix.core.DataManager;
                import java.util.List;
                import ext.ExternalRecord;
                import jakarta.persistence.Column;
                import io.jmix.ui.screen.*;
                import io.jmix.ui.model.*;
                import io.jmix.ui.component.*;
                import org.springframework.beans.factory.annotation.Autowired;
                @UiController @UiDescriptor("view.xml")
                """ + declaration + " {\n" + members + "}";
        source(sources, "Controller", program);
        Files.writeString(resources.resolve("view.xml"),
                "<window xmlns=\"http://jmix.io/schema/ui/window\">" + xml + "</window>");
        List<SourceFile> files = new FileSystemSourceLoader().load(directory, path -> true, List.of(library)).sources();
        ScanContext context = new ScanContext(directory, files, List.of(),
                new FileSystemTextFileLoader().load(directory, ignored -> true));
        JmixScreenDescriptors.install(context);
        return FlowAnalysis.of(files).findings(Set.of(kind)).stream()
                .map(issue -> Nodes.enclosingCallable(issue.finding().node())
                        .map(MethodDeclaration.class::cast).orElseThrow().getNameAsString()).toList();
    }
}
