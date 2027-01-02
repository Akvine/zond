package ru.akvine.zond.loaders;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.types.ResolvedPrimitiveType;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.flow.BytecodeContracts;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.flow.JdbcResultContracts;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;
import ru.akvine.zond.rules.logical.EqualsOnPossibleNullRule;
import ru.akvine.zond.rules.support.CallOverloads;
import ru.akvine.zond.rules.support.ClassLiteralCollections;
import ru.akvine.zond.rules.support.ExactOverloads;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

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
public class LibraryContractsPrecisionTest {
    private Path library;

    public Path source(Path directory, String name, String content) throws IOException {
        Path path = directory.resolve(name);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content);
    }

    @BeforeAll
    public void compile(@TempDir Path directory) throws IOException {
        List<String> options = new ArrayList<>(List.of("-proc:none", "-d", directory.toString()));
        for (String annotation : List.of("NullMarked", "NullUnmarked", "NullnessUnspecified", "Nullable")) {
            options.add(source(directory, annotation + ".java", """
                    package org.jspecify.annotations;
                    import java.lang.annotation.*;
                    @Target({ElementType.TYPE_USE, ElementType.METHOD, ElementType.PACKAGE, ElementType.TYPE})
                    public @interface %s {}
                    """.formatted(annotation)).toString());
        }
        options.add(source(directory, "Column.java", """
                package jakarta.persistence;
                public @interface Column { boolean nullable() default true; }
                """).toString());
        options.add(source(directory, "NotNull.java", """
                package jakarta.validation.constraints;
                public @interface NotNull {}
                """).toString());
        options.add(source(directory, "StoredRow.java", """
                package ext;
                import jakarta.persistence.Column;
                import jakarta.validation.constraints.NotNull;
                public class StoredRow {
                    @Column(nullable = false) @NotNull private String code;
                    @Column @NotNull private String optional;
                    public String getCode() { return code; }
                    public String getLoadedCode() { return _persistence_get_code(); }
                    public String getWrong() { return _persistence_get_optional(); }
                    protected String _persistence_get_code() {
                        _persistence_checkFetched("code");
                        return code;
                    }
                    protected String _persistence_get_optional() {
                        _persistence_checkFetched("optional");
                        return optional;
                    }
                    private void _persistence_checkFetched(String field) {}

                    public String getOptional() { return optional; }
                    public String getLabel() { return code.isEmpty() ? null : code; }
                    public void setCode(String code) { this.code = code; }
                }
                """).toString());
        options.add(source(directory, "Contract.java", """
                package org.jetbrains.annotations;
                public @interface Contract { String value() default ""; boolean pure() default false; }
                """).toString());
        options.add(source(directory, "org/springframework/lang/Contract.java", """
                package org.springframework.lang;
                public @interface Contract { String value(); }
                """).toString());
        options.add(source(directory, "package-info.java", """
                @org.jspecify.annotations.NullMarked package ext;
                """).toString());
        options.add(source(directory, "Edition.java", """
                package ext;
                public record Edition(String title) {}
                """).toString());
        options.add(source(directory, "Api.java", """
                package ext;
                import org.jspecify.annotations.*;
                import org.jetbrains.annotations.Contract;
                public class Api {
                    public int local(int input) { return input; }
                    @Deprecated public static void choose(String input) {}
                    public static void choose(int input) {}
                    public static void choose(Integer input) {}
                    public static void choose(long input) {}
                    public static void choose(String left, String right) {}
                    public static String value(String required, @Nullable String optional) { return required; }
                    @NullUnmarked public static String free(String value) { return value; }
                    public static @Nullable String empty() { return null; }
                    public static @NullnessUnspecified String uncertain(@NullnessUnspecified String a) { return a; }
                    public static <T> T generic(T arg) { return arg; }
                    @NullUnmarked @Contract("_, null -> fail")
                    public static void check(String a, String b) {}
                    @NullUnmarked @Contract("null, null -> fail")
                    public static void pair(String a, String b) {}
                    @NullUnmarked @Contract("_, null -> fail")
                    public static void verify(String name, @Nullable Object actual) { java.util.Objects.requireNonNull(actual); }
                    @NullUnmarked @org.springframework.lang.Contract("_, null -> fail")
                    public static void assertValue(String name, @Nullable Object actual) { verify(name, actual); }
                    @NullUnmarked @Contract("null -> fail")
                    public static void oneOrMore(String... values) { java.util.Objects.requireNonNull(values); }
                    public static String update(int[] data) { data[0] = 2; return "ok"; }
                    @Contract(pure = true) public static String read(int[] data) { return "" + data[0]; }
                    public static class Nested { @Deprecated public static String old() { return "old"; } }
                }
                """).toString());
        options.add(source(directory, "Parent.java", """
                package ext;
                public class Parent {
                    public static boolean wrap(Runnable task) { return true; }
                }
                """).toString());
        options.add(source(directory, "Factory.java", """
                package ext;
                public class Factory extends Parent {
                    public static <T> java.util.List<T> wrap(Iterable<T> inputs) { return null; }
                    public static <T extends Number> T wrap(T value) { return value; }
                    public static CharSequence wrap(CharSequence input) { return input; }
                    @Deprecated public static String wrap(String input) { return input; }
                    public static byte[] wrap(byte[] data) { return data; }
                    public static int wrap(int... inputs) { return inputs.length; }
                    public static long wrap(long value, int multiplier) { return value * multiplier; }
                    public static Class<?> wrap(Class<?> t) { return t; }
                    public static Api.Nested wrap(Api.Nested nested) { return nested; }
                    public static java.util.Map.Entry<?,?> wrap(java.util.Map.Entry<?,?> pair) { return pair; }
                }
                """).toString());
        options.add(source(directory, "More.java", """
                package ext;
                import org.jspecify.annotations.*;
                @NullUnmarked public class More {
                    public static String value(String arg) { return arg; }
                    @NullMarked public static String needed(String arg) { return arg; }
                }
                """).toString());
        options.add(source(directory, "Action.java", """
                package ext;
                import org.jspecify.annotations.*;
                @NullUnmarked public class Action {
                    protected String shortcut;
                    private volatile String changed;
                    @Nullable public String getShortcut() { return shortcut; }
                    @Nullable public String getChanged() { return changed; }
                    @Nullable public String getNext() { String previous = shortcut; shortcut = null; return previous; }
                    @Nullable public String resetAndReturn() { shortcut = null; return shortcut; }
                    public void reset() { shortcut = null; }
                }
                """).toString());
        options.add(source(directory, "Target.java", """
                package ext;
                import org.jspecify.annotations.*;
                @NullUnmarked public interface Target {
                    @Nullable Object getItems();
                    void reset();
                }
                """).toString());
        options.add(source(directory, "ResultSetExtractor.java", """
                package org.springframework.jdbc.core;
                public interface ResultSetExtractor<T> {
                    public T extractData(java.sql.ResultSet result);
                }
                """).toString());
        options.add(source(directory, "JdbcAccessor.java", """
                package org.springframework.jdbc.support;
                import org.jspecify.annotations.Nullable;
                public abstract class JdbcAccessor {
                    public @Nullable javax.sql.DataSource getDataSource() { return null; }
                    public void setDataSource(javax.sql.DataSource source) {}
                }
                """).toString());
        options.add(source(directory, "JdbcTemplate.java", """
                package org.springframework.jdbc.core;
                public class JdbcTemplate extends org.springframework.jdbc.support.JdbcAccessor {
                    public JdbcTemplate() {}
                    public JdbcTemplate(javax.sql.DataSource source) { setDataSource(source); }
                }
                """).toString());
        options.add(source(directory, "NamedParameterJdbcTemplate.java", """
                package org.springframework.jdbc.core.namedparam;
                import org.jspecify.annotations.Nullable;
                import org.springframework.jdbc.core.ResultSetExtractor;
                public abstract class NamedParameterJdbcTemplate {
                    public abstract <T> @Nullable T query(String sql, java.util.Map<String, ?> args, ResultSetExtractor<T> reader);
                    public abstract <T> @Nullable T queryForObject(String sql, Class<T> target);
                    public abstract <T> @Nullable T queryForObject(String sql, ResultSetExtractor<T> mapper);
                }
                """).toString());
        options.add(source(directory, "Catalog.java", """
                package ext;
                public interface Catalog<T> {
                    public Iterable<T> items();
                    public void store(T value);
                }
                """).toString());
        options.add(source(directory, "Holder.java", """
                package ext;
                public class Holder<T> {
                    public T current() { return null; }
                }
                """).toString());
        options.add(source(directory, "Codes.java", """
                package ext;
                public class Codes extends Holder<Long> {}
                """).toString());
        options.add(source(directory, "BookCatalog.java", """
                package ext;
                import java.util.List;
                public interface BookCatalog extends Catalog<String> {
                    @Override public List<String> items();
                    @Override public void store(String value);
                    public List<String> items(int limit);
                    public default Runnable cleanup() { return () -> store("empty"); }
                }
                """).toString());
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, options.toArray(String[]::new))).isZero();
        library = directory.resolve("contracts.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(library));
             Stream<Path> classes = Files.walk(directory)) {
            for (Path file : classes.filter(path -> path.toString().endsWith(".class")).toList()) {
                out.putNextEntry(new JarEntry(directory.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, out);
                out.closeEntry();
            }
        }
    }

    @Test
    public void listsOnlySourceLevelMethodsOfCompiledInterfaces() {
        ProjectTypeSolver solver = new ProjectTypeSolver(List.of(library));
        ResolvedReferenceTypeDeclaration catalog = solver.solver().solveType("ext.BookCatalog");

        assertThat(catalog.getDeclaredMethods()).extracting(ResolvedMethodDeclaration::getSignature)
                .containsExactlyInAnyOrder("items()", "items(int)", "store(java.lang.String)", "cleanup()");
        assertThat(catalog.getDeclaredMethods()).filteredOn(method -> method.getName().equals("items"))
                .extracting(method -> method.getReturnType().describe())
                .containsOnly("java.util.List<java.lang.String>");
    }

    @Test
    public void preservesCovariantReturnAndOverloadsInInheritedCalls(@TempDir Path directory) throws IOException {
        source(directory, "src/main/java/example/Books.java", """
                package example;
                public interface Books extends ext.BookCatalog {
                    public default String first() { return items().get(0).trim(); }
                    public default int count() { return items(5).size(); }
                }
                """);
        SourceFile source = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                .sources().getFirst();
        List<MethodCallExpr> calls = source.nodesOf(MethodCallExpr.class);
        assertThat(calls).filteredOn(call -> call.getNameAsString().equals("items")).hasSize(2)
                .allSatisfy(call -> assertThat(Types.resolve(call).map(ResolvedType::describe))
                        .contains("java.util.List<java.lang.String>"));
        assertThat(calls).filteredOn(call -> call.getNameAsString().equals("get")).singleElement()
                .satisfies(call -> assertThat(Types.resolve(call).map(ResolvedType::describe))
                        .contains("java.lang.String"));
    }

    @Test
    public void distinguishesSqlNullFromNoRowsAndUsesOnlyGuaranteedExtractorResults(@TempDir Path directory)
            throws IOException {
        source(directory, "src/main/java/example/Rows.java", """
                package example;
                import java.util.Optional;
                import org.springframework.jdbc.core.ResultSetExtractor;
                public class Rows implements ResultSetExtractor<Optional<String>> {
                    public static final Rows INSTANCE = new Rows();
                    public static final Rows CUSTOM = new Rows() {
                        public Optional<String> extractData(java.sql.ResultSet row) { return null; }
                    };
                    public static Rows replacement = new Rows();
                    public Optional<String> extractData(java.sql.ResultSet row) {
                        if (row == null) { return Optional.empty(); }
                        return Optional.ofNullable(row.toString());
                    }
                }
                """);
        source(directory, "src/main/java/example/Partial.java", """
                package example;
                import java.util.Optional;
                import org.springframework.jdbc.core.ResultSetExtractor;
                public class Partial implements ResultSetExtractor<Optional<String>> {
                    public Optional<String> extractData(java.sql.ResultSet row) {
                        if (row == null) { return null; }
                        return Optional.empty();
                    }
                }
                """);
        source(directory, "src/main/java/example/Caller.java", """
                package example;
                import java.util.Date;
                import java.util.Optional;
                import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
                class Parent { protected NamedParameterJdbcTemplate jdbc; }
                class Caller extends Parent {
                    public Date clock() { return jdbc.queryForObject("SELECT current_timestamp FROM app.clock", Date.class); }
                    public long now() { return clock().getTime(); }
                    public long direct() { return jdbc.queryForObject("SELECT current_timestamp", Date.class).getTime(); }
                    public long column() { return jdbc.queryForObject("SELECT end_at FROM job", Date.class).getTime(); }
                    public long union() { return jdbc.queryForObject("SELECT current_timestamp UNION SELECT NULL", Date.class).getTime(); }
                    public long external(String sql) { return jdbc.queryForObject(sql, Date.class).getTime(); }
                    public int mapper() { return jdbc.queryForObject("SELECT current_timestamp", rs -> (String) null).length(); }
                    public Optional<String> fetch() { return jdbc.query("SELECT name", java.util.Map.of("id", 1), Rows.INSTANCE); }
                    public boolean valid() { return fetch().isEmpty(); }
                    public boolean sometimes() { return jdbc.query("SELECT name", java.util.Map.of("id", 1), new Partial()).isEmpty(); }
                    public boolean anonymous() { return jdbc.query("SELECT name", java.util.Map.of("id", 1), Rows.CUSTOM).isEmpty(); }
                    public boolean mutable() { return jdbc.query("SELECT name", java.util.Map.of("id", 1), Rows.replacement).isEmpty(); }
                }
                """);
        List<SourceFile> sources = new FileSystemSourceLoader().load(directory, path -> true, List.of(library)).sources();
        List<MethodCallExpr> queries = sources.stream()
                .flatMap(file -> file.nodesOf(MethodCallExpr.class).stream())
                .filter(call -> call.getNameAsString().equals("query")).toList();
        assertThat(queries).hasSize(4).allSatisfy(query -> assertThat(query.findCompilationUnit().orElseThrow()
                .getData(BytecodeContracts.KEY).annotations(query).nullable()).as(query.toString()).isTrue());
        assertThat(queries).filteredOn(JdbcResultContracts::nonNull).extracting(Object::toString)
                .containsExactly("jdbc.query(\"SELECT name\", java.util.Map.of(\"id\", 1), Rows.INSTANCE)");
        List<FlowAnalysis.Located> findings = FlowAnalysis.of(sources)
                .findings(Set.of(FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE));
        assertThat(findings).extracting(issue -> Nodes.enclosingCallable(issue.finding().node())
                        .map(MethodDeclaration.class::cast).orElseThrow().getNameAsString())
                .containsExactlyInAnyOrder("column", "union", "external", "mapper", "sometimes", "anonymous", "mutable");
    }

    @Test
    public void distinguishesManagedAndManuallyConstructedTemplates(@TempDir Path directory) throws IOException {
        String body = """
                package example;
                import org.springframework.jdbc.core.JdbcTemplate;
                import javax.sql.DataSource;
                @Configuration class Config {
                    @Bean public JdbcTemplate template(DataSource source) { return new JdbcTemplate(source); }
                }
                @Service class Managed {
                    private final JdbcTemplate template;
                    public Managed(JdbcTemplate template) { this.template = template; }
                    public void managed() { template.getDataSource().toString(); }
                }
                @Service class Reset {
                    private final JdbcTemplate template;
                    public Reset(JdbcTemplate template) { this.template = template; }
                    public void reset(DataSource source) { template.setDataSource(source); }
                    public void changed() { template.getDataSource().toString(); }
                }
                class Other {
                    private final JdbcTemplate template;
                    public Other(JdbcTemplate template) { this.template = template; }
                    public void plain() { template.getDataSource().toString(); }
                    public void direct() { new JdbcTemplate().getDataSource().toString(); }
                }
                """;
        assertThat(jdbcWarnings(directory, body)).containsExactlyInAnyOrder("plain", "direct", "changed");
        assertThat(jdbcWarnings(directory, body + "class Manual { Managed m = new Managed(new JdbcTemplate()); }"))
                .containsExactlyInAnyOrder("plain", "direct", "changed", "managed");
        assertThat(jdbcWarnings(directory, body.replace("new JdbcTemplate(source)", "new JdbcTemplate()")))
                .containsExactlyInAnyOrder("plain", "direct", "changed", "managed");
    }

    private List<String> jdbcWarnings(Path directory, String program) throws IOException {
        Path caller = directory.resolve("src/main/java/example/Managed.java");
        Files.createDirectories(caller.getParent());
        Files.writeString(caller, program);
        List<SourceFile> sources = new FileSystemSourceLoader().load(directory, path -> true, List.of(library)).sources();
        return FlowAnalysis.of(sources).findings(Set.of(FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE)).stream()
                .map(issue -> Nodes.enclosingCallable(issue.finding().node())
                        .map(MethodDeclaration.class::cast).orElseThrow().getNameAsString()).toList();
    }

    @Test
    public void requiredColumnIsTrustedOnlyOnFreshlyLoadedInstances(@TempDir Path directory) throws IOException {
        source(directory, "Caller.java", """
                import ext.StoredRow;
                class Caller {
                    void run(DataManager dataManager, StoredRow input) {
                        StoredRow row = dataManager.load(StoredRow.class).one();
                        check(row.getCode().equals("A"));
                        check(row.getOptional().equals("B"));
                        check(row.getLabel().equals("C"));
                        check(input.getCode().equals("D"));
                        row.setCode(null);
                        check(row.getCode().equals("A"));
                    }
                }
                """);
        SourceFile caller = new FileSystemSourceLoader().load(directory, path -> true, List.of(library)).sources().getFirst();
        BytecodeContracts metadata = caller.unit().getData(BytecodeContracts.KEY);
        assertThat(metadata.readsRequiredColumn("ext.StoredRow", "getCode")).isTrue();
        assertThat(metadata.readsRequiredColumn("ext.StoredRow", "getLoadedCode")).isTrue();
        assertThat(metadata.readsRequiredColumn("ext.StoredRow", "getWrong")).isFalse();
        assertThat(metadata.readsRequiredColumn("ext.StoredRow", "getLabel")).isFalse();
        assertThat(metadata.readsRequiredColumn("ext.StoredRow", "getOptional")).isFalse();
        assertThat(new EqualsOnPossibleNullRule().check(caller))
                .extracting(finding -> finding.line()).containsExactly(6, 7, 8, 10);
    }

    public SourceFile use(Path directory, String expression) throws IOException {
        source(directory, "Caller.java", "import ext.Api; import ext.More; class Caller { void run() { "
                + expression + "; } }");
        return new FileSystemSourceLoader().load(directory, path -> true, List.of(library)).sources().getFirst();
    }

    public BytecodeContracts.Annotations metadata(Path directory, String expression) throws IOException {
        SourceFile source = use(directory, expression);
        return source.unit().getData(BytecodeContracts.KEY).annotations(source.nodesOf(MethodCallExpr.class).getFirst());
    }

    @Test
    public void trustsStableGetterGuardsUntilTheReceiverChanges(@TempDir Path directory) throws IOException {
        source(directory, "Caller.java", """
                import ext.Action;
                import ext.Target;
                class Caller extends Action {
                    int implicit() {
                        if (getShortcut() != null) { return getShortcut().length(); }
                        return 0;
                    }
                    int explicitThis() {
                        if (this.getShortcut() == null) { return 0; }
                        return getShortcut().length();
                    }
                    int narrowed(Target target) {
                        if (!(target.getItems() instanceof String)) { throw new IllegalStateException(); }
                        String items = (String) target.getItems();
                        return items.length();
                    }
                    int copied(Action event) {
                        String previous = event.getShortcut();
                        if (previous != null) { return event.getShortcut().length(); }
                        return 0;
                    }
                    int selfMutation() {
                        if (getShortcut() == null) { return 0; }
                        reset();
                        return getShortcut().length();
                    }
                    int directWrite() {
                        if (getShortcut() == null) { return 0; }
                        this.shortcut = null;
                        return getShortcut().length();
                    }
                    int annotatedMutation(Action event) {
                        if ((event).getShortcut() == null) { return 0; }
                        event.resetAndReturn();
                        return (event).getShortcut().length();
                    }
                    int mutationBeforeCheck(Action event) {
                        String previous = event.getShortcut();
                        event.reset();
                        if (previous != null) { return event.getShortcut().length(); }
                        return 0;
                    }
                    int reassigned(Action event, String replacement) {
                        String previous = event.getShortcut();
                        previous = replacement;
                        if (previous != null) { return event.getShortcut().length(); }
                        return 0;
                    }
                    int differentReceiver(Target target, Target other) {
                        if (!(target.getItems() instanceof String)) { return 0; }
                        return ((String) other.getItems()).length();
                    }
                    int throughAlias(Target target) {
                        Target alias = target;
                        if (!(target.getItems() instanceof String)) { return 0; }
                        alias.reset();
                        return ((String) target.getItems()).length();
                    }
                    int volatileRead() {
                        if (getChanged() != null) { return getChanged().length(); }
                        return 0;
                    }
                    int advancing() {
                        if (getNext() != null) { return getNext().length(); }
                        return 0;
                    }
                }
                """);
        List<SourceFile> sources = new FileSystemSourceLoader().load(directory, path -> true, List.of(library)).sources();
        List<FlowAnalysis.Located> findings = FlowAnalysis.of(sources)
                .findings(Set.of(FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE));
        assertThat(findings).extracting(issue -> Nodes.enclosingCallable(issue.finding().node())
                        .map(MethodDeclaration.class::cast).orElseThrow().getNameAsString())
                .containsExactlyInAnyOrder("selfMutation", "directWrite", "annotatedMutation",
                        "mutationBeforeCheck", "reassigned", "differentReceiver", "throughAlias", "volatileRead",
                        "advancing");
    }

    @Test
    public void packageDefaultsRespectNullableParameters(@TempDir Path directory) throws IOException {
        BytecodeContracts.Annotations contract = metadata(directory, "Api.value(null, null)");
        assertThat(contract.required()).isTrue();
        assertThat(contract.nonNull()).containsExactly(0);
        SourceFile source = use(directory, "Api.value(null, null)");
        assertThat(FlowAnalysis.of(List.of(source)).findings(Set.of(FlowAnalysis.Kind.NULL_ARGUMENT))).hasSize(1);
    }

    @Test
    public void methodCanCancelPackageDefault(@TempDir Path directory) throws IOException {
        BytecodeContracts.Annotations contract = metadata(directory, "Api.free(null)");
        assertThat(contract.required()).isFalse();
        assertThat(contract.nonNull()).isEmpty();
    }

    @Test
    public void classCanCancelAndMethodRestoreDefault(@TempDir Path directory) throws IOException {
        assertThat(metadata(directory, "More.value(null)").nonNull()).isEmpty();
        assertThat(metadata(directory, "More.needed(null)").nonNull()).containsExactly(0);
    }

    @Test
    public void unspecifiedUsageAndTypeVariablesRemainUnknown(@TempDir Path directory) throws IOException {
        BytecodeContracts.Annotations contract = metadata(directory, "Api.uncertain(null)");
        assertThat(contract.required()).isFalse();
        assertThat(contract.nonNull()).isEmpty();
        assertThat(metadata(directory, "Api.generic(null)").required()).isFalse();
    }

    @Test
    public void nullableReturnOverridesPackageDefault(@TempDir Path directory) throws IOException {
        BytecodeContracts.Annotations contract = metadata(directory, "Api.empty()");
        assertThat(contract.nullable()).isTrue();
        assertThat(contract.required()).isFalse();
    }

    @Test
    public void onlyIndependentNullFailuresImplyRequiredParameters(@TempDir Path directory) throws IOException {
        assertThat(metadata(directory, "Api.check(null, null)").nonNull()).containsExactly(1);
        assertThat(metadata(directory, "Api.pair(null, null)").nonNull()).isEmpty();
    }

    @Test
    public void nonNullResultsDoNotProveArgumentsRemainUnchanged(@TempDir Path directory) throws IOException {
        SourceFile source = use(directory, """
                int[] mutable = new int[] {0};
                Api.update(mutable);
                int changed = 1 / mutable[0];
                int[] stable = new int[] {0};
                Api.read(stable);
                int unchanged = 1 / stable[0]
                """.stripTrailing());
        assertThat(FlowAnalysis.of(List.of(source)).findings(Set.of(FlowAnalysis.Kind.DIVISION_BY_ZERO)))
                .extracting(issue -> issue.finding().node().getBegin().orElseThrow().line)
                .containsExactly(6);
    }

    @Test
    public void nestedClassUsesBinaryNameForMetadata(@TempDir Path directory) throws IOException {
        assertThat(metadata(directory, "Api.Nested.old()").deprecated()).isTrue();
    }

    @Test
    public void repeatedStaticSelectionsPreserveActualTypesAndBytecodeMetadata(@TempDir Path directory)
            throws IOException {
        source(directory, "Caller.java", """
                import static ext.Api.choose;
                import static ext.Api.generic;
                class Caller {
                    public void call(int number, Integer boxed, String label) {
                        choose("first");
                        choose("second");
                        choose(label);
                        choose(1);
                        choose(number);
                        choose(boxed);
                        choose(1L);
                        choose("left", "right");
                        choose("key", "value");
                        String s = generic("name");
                        Integer i = generic(boxed);
                    }
                }
                """);
        SourceFile caller = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                .sources().getFirst();
        List<MethodCallExpr> calls = caller.nodesOf(MethodCallExpr.class);
        List<ResolvedMethodDeclaration> selected = calls.stream().map(Types::bytecodeMethod)
                .map(target -> target.orElseThrow()).toList();
        assertThat(selected.get(0)).isSameAs(selected.get(1)).isSameAs(selected.get(2));
        assertThat(selected.get(3)).isSameAs(selected.get(4));
        assertThat(selected.get(7)).isSameAs(selected.get(8));
        assertThat(selected.subList(0, 9)).extracting(target -> target.toDescriptor())
                .containsExactly("(Ljava/lang/String;)V", "(Ljava/lang/String;)V", "(Ljava/lang/String;)V",
                        "(I)V", "(I)V", "(Ljava/lang/Integer;)V", "(J)V",
                        "(Ljava/lang/String;Ljava/lang/String;)V", "(Ljava/lang/String;Ljava/lang/String;)V");
        BytecodeContracts contracts = caller.unit().getData(BytecodeContracts.KEY);
        assertThat(calls.subList(0, 9)).extracting(site -> contracts.annotations(site).deprecated())
                .containsExactly(true, true, true, false, false, false, false, false, false);
        assertThat(Types.resolve(calls.get(9)).map(ResolvedType::describe)).contains("java.lang.String");
        assertThat(Types.resolve(calls.get(10)).map(ResolvedType::describe)).contains("java.lang.Integer");
    }

    @Test
    public void aStaticImportCannotReplaceNestedOrAnonymousMethods(@TempDir Path directory) throws IOException {
        source(directory, "Scopes.java", """
                import static ext.Api.choose;
                class Scopes {
                    public void run() {
                        choose("outside");
                        new Runnable() {
                            public void choose(String x) {}
                            public void run() { choose("anonymous"); }
                        };
                    }
                    public class Inner {
                        public void choose(String x) {}
                        public void run() { choose("inside"); }
                    }
                    public void end() { choose("end"); }
                }
                """);
        SourceFile caller = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                .sources().getFirst();
        List<MethodCallExpr> calls = caller.nodesOf(MethodCallExpr.class);
        assertThat(Types.isLibraryCall(calls.get(0))).isTrue();
        assertThat(Types.declaration(calls.get(1))).isPresent();
        assertThat(Types.declaration(calls.get(2))).isPresent();
        assertThat(Types.bytecodeMethod(calls.getLast()).orElseThrow())
                .isSameAs(Types.bytecodeMethod(calls.getFirst()).orElseThrow());
    }

    @Test
    public void fixedResultOfAnImportedFactoryDoesNotEraseGenericOrLocalResults(@TempDir Path directory)
            throws IOException {
        source(directory, "Caller.java", """
                import static ext.Api.*;
                class Caller {
                    public void call() {
                        free("first").trim();
                        free("other").trim();
                        value("first", "second").trim();
                        empty();
                        generic(42);
                        generic("string");
                    }
                    public class Inner {
                        public int free(String input) { return 1; }
                        public void test() { free("own"); }
                    }
                }
                """);
        SourceFile source = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                .sources().getFirst();
        List<MethodCallExpr> calls = source.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> call.getScope().isEmpty()).toList();
        assertThat(calls.stream().map(Types::resolve).map(type -> type.orElseThrow().describe()))
                .containsExactly("java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String",
                        "java.lang.Integer", "java.lang.String", "int");
        assertThat(CallOverloads.imported(calls.getFirst())).isNotNull()
                .isSameAs(CallOverloads.imported(calls.get(1)));
        assertThat(CallOverloads.imported(calls.getLast())).isNull();
    }

    @Test
    public void repeatedLibraryLookupsRetainMethodAndStaticContext() {
        ProjectTypeSolver solver = new ProjectTypeSolver(List.of(library));
        LibraryClass declaration = (LibraryClass) solver.solver().solveType("ext.Api");
        List<ResolvedType> integer = List.of(ResolvedPrimitiveType.INT);
        ResolvedMethodDeclaration selected = declaration.solveMethod("choose", integer, true)
                .getCorrespondingDeclaration();
        assertThat(selected.getSignature()).isEqualTo("choose(int)");
        assertThat(declaration.solveMethod("choose", integer, true).getCorrespondingDeclaration()).isSameAs(selected);
        assertThat(declaration.solveMethod("choose", List.of(ResolvedPrimitiveType.LONG), true)
                .getCorrespondingDeclaration().getSignature()).isEqualTo("choose(long)");
        assertThat(declaration.solveMethod("local", integer, false).isSolved()).isTrue();
        assertThat(declaration.solveMethod("local", integer, true).isSolved()).isFalse();
        assertThat(declaration.solveMethod("missing", integer, false).isSolved()).isFalse();
        assertThat(solver.solver().solveType("ext.Edition")).isNotInstanceOf(LibraryClass.class);
        assertThat(solver.solver().solveType("ext.Catalog")).isInstanceOf(LibraryInterface.class);
        assertThat(solver.solver().solveType("org.jspecify.annotations.Nullable")).isNotInstanceOf(LibraryInterface.class);
    }

    @Test
    public void cacheSeparatesBoundsAndBypassesCapturesAndTypeVariables(@TempDir Path directory) throws IOException {
        source(directory, "Caller.java", """
                import java.util.List;
                class Caller<T> {
                    public void call(List<? super String> lower, List<? extends String> upper, List<T> unknown,
                                     List<?> all, List<List<?>> nested, List<String> exact) {}
                }
                """);
        SourceFile caller = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                .sources().getFirst();
        List<ResolvedType> parameters = caller.nodesOf(MethodDeclaration.class).getFirst().getParameters()
                .stream().map(parameter -> parameter.getType().resolve()).toList();

        LibraryClass.Signature lower = LibraryClass.Signature.of("accept", List.of(parameters.get(0)), true);
        LibraryClass.Signature upper = LibraryClass.Signature.of("accept", List.of(parameters.get(1)), true);
        LibraryClass.Signature all = LibraryClass.Signature.of("accept", List.of(parameters.get(3)), true);
        LibraryClass.Signature exact = LibraryClass.Signature.of("accept", List.of(parameters.get(5)), true);
        assertThat(List.of(lower, upper, all, exact)).doesNotHaveDuplicates();
        assertThat(LibraryClass.Signature.of("accept", List.of(parameters.get(2)), true)).isNull();
        assertThat(LibraryClass.Signature.of("accept", List.of(parameters.get(4)), true)).isNull();
        assertThat(LibraryClass.Signature.of("accept", parameters.subList(0, 2), true)).isNull();
        assertThat(LibraryClass.Signature.of("accept", List.of(ResolvedPrimitiveType.INT, ResolvedPrimitiveType.INT,
                ResolvedPrimitiveType.INT), true)).isNull();
        assertThat(LibraryClass.Signature.of("accept", List.of(parameters.get(5)), false)).isNotEqualTo(exact);
    }

    @Test
    public void overloadedFactoriesRetainInheritedNestedGenericAndVariableArityChoices(@TempDir Path directory)
            throws IOException {
        source(directory, "UseFactory.java", """
                import static ext.Factory.wrap;
                class UseFactory {
                    public void build(String text, StringBuilder other, Number count, Runnable work,
                                      ext.Api.Nested nested, byte[] payload, java.util.Map.Entry<String, Long> entry) {
                        wrap(text);
                        wrap(other);
                        wrap(count);
                        wrap(work);
                        wrap(nested);
                        wrap(payload);
                        wrap(2, 3, 5);
                        wrap(100L, 2);
                        wrap(entry);
                    }
                }
                """);
        SourceFile caller = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                .sources().getFirst();
        List<MethodCallExpr> calls = caller.nodesOf(MethodCallExpr.class);
        List<ResolvedMethodDeclaration> selected = calls.stream().map(Types::bytecodeMethod)
                .map(target -> target.orElseThrow()).toList();
        assertThat(selected.getFirst()).isInstanceOf(LibraryMethods.Method.class);
        assertThat(selected).extracting(ResolvedMethodDeclaration::toDescriptor).containsExactly(
                "(Ljava/lang/String;)Ljava/lang/String;", "(Ljava/lang/CharSequence;)Ljava/lang/CharSequence;",
                "(Ljava/lang/Number;)Ljava/lang/Number;", "(Ljava/lang/Runnable;)Z",
                "(Lext/Api$Nested;)Lext/Api$Nested;", "([B)[B", "([I)I", "(JI)J",
                "(Ljava/util/Map$Entry;)Ljava/util/Map$Entry;");
        BytecodeContracts contracts = caller.unit().getData(BytecodeContracts.KEY);
        assertThat(calls).extracting(site -> contracts.annotations(site).deprecated())
                .containsExactly(true, false, false, false, false, false, false, false, false);
    }

    @Test
    public void overloadMetadataCannotRetainBindingsFromEarlierCalls(@TempDir Path directory) throws IOException {
        source(directory, "Select.java", """
                import java.util.List;
                import ext.Factory;
                class Select {
                    public void build(Iterable<Integer> ids, Iterable<String> labels, Integer small, Long large) {
                        List<Integer> left = Factory.wrap(ids);
                        List<String> right = Factory.wrap(labels);
                        Integer first = Factory.wrap(small);
                        Long second = Factory.wrap(large);
                    }
                }
                """);
        SourceFile caller = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                .sources().getFirst();
        List<MethodCallExpr> calls = caller.nodesOf(MethodCallExpr.class);
        assertThat(calls).extracting(site -> Types.resolve(site).map(ResolvedType::describe).orElse("?"))
                .containsExactly("java.util.List<java.lang.Integer>", "java.util.List<java.lang.String>",
                        "java.lang.Integer", "java.lang.Long");
    }

    public SourceFile guarded(Path directory, String guard) throws IOException {
        return guarded(directory, guard, "String");
    }

    public SourceFile guarded(Path directory, String guard, String type) throws IOException {
        source(directory, "Caller.java", """
                import ext.Api;
                import org.jspecify.annotations.Nullable;
                public class Caller {
                    public int run(@Nullable %s value) {
                        %s;
                        return value.hashCode();
                    }
                }
                """.formatted(type, guard));
        return new FileSystemSourceLoader().load(directory, path -> true, List.of(library)).sources().getFirst();
    }

    @Test
    public void nullChecksInBinaryContractsAreSeparateFromNullArgumentRequirements(@TempDir Path directory)
            throws IOException {
        for (String guard : List.of("verify", "assertValue")) {
            BytecodeContracts.Annotations contract = metadata(directory, "Api." + guard + "(\"input\", null)");
            assertThat(contract.checked()).containsExactly(1);
            assertThat(contract.nonNull()).isEmpty();
            SourceFile source = guarded(directory, "Api." + guard + "(\"input\", value)");
            assertThat(new PossibleNullDereferenceRule().check(source)).isEmpty();
        }
        assertThat(metadata(directory, "Api.pair(null, null)").checked()).isEmpty();
        SourceFile source = guarded(directory, "Api.pair(\"input\", value)");
        assertThat(new PossibleNullDereferenceRule().check(source)).hasSize(1);
    }

    @Test
    public void nullCheckOfAVarargsArrayDoesNotCheckTheFirstElement(@TempDir Path directory) throws IOException {
        SourceFile source = guarded(directory, "Api.oneOrMore(value)");
        assertThat(new PossibleNullDereferenceRule().check(source)).hasSize(1);
        SourceFile array = guarded(directory, "Api.oneOrMore(value)", "String[]");
        assertThat(new PossibleNullDereferenceRule().check(array)).isEmpty();
    }

    @Test
    public void directAncestorsBelongToTheirModuleAndCannotBeReorderedByAnotherCaller() {
        ProjectTypeSolver first = new ProjectTypeSolver(List.of(library));
        ProjectTypeSolver second = new ProjectTypeSolver(List.of(library));
        for (String name : List.of("ext.Codes", "ext.BookCatalog")) {
            List<String> expected = name.equals("ext.Codes") ? List.of("ext.Holder<java.lang.Long>")
                    : List.of("java.lang.Object", "ext.Catalog<java.lang.String>");
            ResolvedReferenceTypeDeclaration owner = first.solver().solveType(name);
            List<ResolvedReferenceType> initial = owner.getAncestors(false);
            assertThat(initial).extracting(ResolvedType::describe).containsExactlyElementsOf(expected);
            ResolvedReferenceType parent = initial.getLast();
            initial.clear();
            assertThat(owner.getAncestors(false).getLast()).isSameAs(parent);
            assertThat(owner.getAncestors(true)).extracting(ResolvedType::describe).containsExactlyElementsOf(expected);
            assertThat(second.solver().solveType(name).getAncestors(false).getLast()).isNotSameAs(parent);
        }
    }

    @Test
    public void assignmentTargetDeterminesTheElementTypeOfAClassLiteralCollection(@TempDir Path directory)
            throws IOException {
        Path input = source(directory, "Kinds.java", """
                import java.util.*;
                public class Kinds {
                    private final Set<Class<?>> all = Set.of(Date.class, Calendar.class, Long.class);
                    public List<Class<?>> known() { return List.of(Integer.class, String.class, Runnable.class); }
                    public Set<Class<String>> strings() { return Set.of(String.class); }
                    public Set<Class<?>> explicit() { return Set.<Class<?>>of(String.class); }
                    public List<Class<?>> array() { return Arrays.asList(String.class, Integer.class); }
                }
                """);
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", input.toString())).isZero();
        List<String> expected = List.of("java.util.Set<java.lang.Class<?>>", "java.util.List<java.lang.Class<?>>",
                "java.util.Set<java.lang.Class<java.lang.String>>", "java.util.Set<java.lang.Class<?>>",
                "java.util.List<java.lang.Class<?>>");
        for (boolean reverse : List.of(false, true)) {
            SourceFile source = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                    .sources().getFirst();
            List<MethodCallExpr> calls = source.nodesOf(MethodCallExpr.class);
            if (reverse) {
                calls.reversed().forEach(Types::bytecodeMethod);
            }
            assertThat(calls).extracting(site -> Types.resolve(site).map(ResolvedType::describe).orElse("?"))
                    .containsExactlyElementsOf(expected);
        }
    }

    @Test
    public void aMissingAncestorDoesNotHideThePrimitiveResultUsedForStaticOverloadSelection(@TempDir Path directory)
            throws IOException {
        String body = """
                import static ext.Api.choose;
                class Entry extends MissingParent {}
                class Client {
                    private int count(Object item) { return 1; }
                    private long total(Object item) { return 2L; }
                    public void check(Entry item) {
                        choose(count(item));
                        choose(total(item));
                    }
                }
                """;
        source(directory, "Client.java", body);
        for (boolean argumentsFirst : List.of(false, true)) {
            SourceFile source = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                    .sources().getFirst();
            List<MethodCallExpr> calls = source.nodesOf(MethodCallExpr.class);
            if (argumentsFirst) {
                calls.stream().filter(call -> !call.getNameAsString().equals("choose")).forEach(Types::resolve);
            }
            List<MethodCallExpr> imported = calls.stream().filter(call -> call.getNameAsString().equals("choose")).toList();
            assertThat(imported).extracting(call -> Types.bytecodeMethod(call).orElseThrow().getSignature())
                    .containsExactly("choose(int)", "choose(long)");
            assertThat(imported).extracting(call -> ExactOverloads.recover(call).orElseThrow().getSignature())
                    .containsExactly("choose(int)", "choose(long)");
        }
        source(directory, "Client.java", body.replace("class Client {", "class Client { public void choose(int i) {}"));
        SourceFile shadowed = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                .sources().getFirst();
        assertThat(shadowed.nodesOf(MethodCallExpr.class)).filteredOn(call -> call.getNameAsString().equals("choose"))
                .allSatisfy(call -> assertThat(ExactOverloads.recover(call)).isEmpty());
        source(directory, "Client.java", "import static another.Api.choose;\n" + body);
        SourceFile ambiguous = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                .sources().getFirst();
        assertThat(ambiguous.nodesOf(MethodCallExpr.class)).filteredOn(call -> call.getNameAsString().equals("choose"))
                .allSatisfy(call -> assertThat(ExactOverloads.recover(call)).isEmpty());
    }

    @Test
    public void classLiteralsUseTheUniqueApplicableIterableParameterButNotAnAmbiguousTarget(@TempDir Path directory)
            throws IOException {
        String input = """
                import java.util.*;
                interface Tag {}
                class Builder {
                    public Builder with(Iterable<Class<?>> types) { return this; }
                    public Builder with(Class<?>[] types) { return this; }
                }
                class Use {
                    public void call() {
                        new Builder().with(List.of(String.class, Tag.class, Integer.class));
                    }
                }
                """;
        Path java = source(directory, "Use.java", input);
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", java.toString())).isZero();
        for (boolean reverse : List.of(false, true)) {
            SourceFile source = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                    .sources().getFirst();
            List<MethodCallExpr> calls = source.nodesOf(MethodCallExpr.class);
            if (reverse) {
                calls.reversed().forEach(Types::resolve);
            }
            MethodCallExpr use = calls.getFirst();
            assertThat(Types.bytecodeMethod(use).orElseThrow().getSignature())
                    .isEqualTo("with(java.lang.Iterable<java.lang.Class<?>>)");
            assertThat(Types.resolve(use).orElseThrow().describe()).isEqualTo("Builder");
            assertThat(Types.resolve(calls.getLast()).orElseThrow().describe())
                    .isEqualTo("java.util.List<java.lang.Class<?>>");
        }
        source(directory, "Use.java", input.replace("Class<?>[] types", "Collection<Class<?>> types"));
        SourceFile competing = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                .sources().getFirst();
        List<MethodCallExpr> calls = competing.nodesOf(MethodCallExpr.class);
        assertThat(ExactOverloads.recover(calls.getFirst())).isEmpty();
        assertThat(ClassLiteralCollections.target(calls.getLast())).isEmpty();
    }

    @Test
    public void memberAfterACollectionFactoryResolvesInEitherTraversalOrder(@TempDir Path directory)
            throws IOException {
        source(directory, "Commands.java", """
                import java.util.*;
                interface Tag {}
                class Commands {
                    public Commands accept(Iterable<Class<?>> types) { return this; }
                    public Commands accept(Class<?>[] types) { return this; }
                    public String build() { return ""; }
                    public String generate() {
                        return new Commands().accept(List.of(Integer.class, String.class, Tag.class)).build();
                    }
                }
                """);
        for (boolean argumentsFirst : List.of(false, true)) {
            SourceFile source = new FileSystemSourceLoader().load(directory, path -> true, List.of(library))
                    .sources().getFirst();
            List<MethodCallExpr> calls = source.nodesOf(MethodCallExpr.class);
            if (argumentsFirst) {
                calls.reversed().forEach(Types::bytecodeMethod);
            }
            assertThat(Types.bytecodeMethod(calls.getFirst()).orElseThrow().getQualifiedSignature())
                    .isEqualTo("Commands.build()");
            assertThat(ExactOverloads.recover(calls.getFirst()).orElseThrow().getQualifiedSignature())
                    .isEqualTo("Commands.build()");
        }
    }
}
