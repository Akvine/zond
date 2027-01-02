package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.ProjectUsages;
import ru.akvine.zond.rules.support.Types;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class NestedContractPrecisionTest {
    private static final String API = """
            package %s;
            public interface %s {
                public interface Request extends Base<Request> {}
                public interface Base<S extends Base<S>> {
                    public S send(String... keys);
                    public S send(long key);
                }
            }
            """;

    public List<SourceFile> load(Path root) throws IOException {
        Map<String, String> samples = Map.of(
                "api/Remote.java", API.formatted("api", "Remote"),
                "facade/View.java", API.formatted("facade", "View"),
                "api/Client.java", """
                        package api;
                        public class Client implements Remote {
                            public class Sender implements Request {
                                public Request send(String... keys) { return this; }
                                public Request send(long key) { return this; }
                            }
                        }
                        """,
                "facade/Adapter.java", """
                        package facade;
                        import api.Remote;
                        public class Adapter implements View {
                            public class Wrapper implements Request {
                                private final Remote.Request delegate;
                                public Wrapper(Remote.Request delegate) { this.delegate = delegate; }
                                public Request send(String... keys) { this.delegate.send(keys); return this; }
                                public Request send(long key) { this.delegate.send(key); return this; }
                            }
                            public static void main(String[] args) {
                                Adapter adapter = new Adapter();
                                Remote.Request transport = new api.Client().new Sender();
                                View.Request wrapper = adapter.new Wrapper(transport);
                                wrapper.send("ready");
                                wrapper.send(7L);
                            }
                        }
                        """);
        Path sources = Files.createDirectories(root.resolve("src/main/java"));
        List<String> options = new ArrayList<>(List.of("-proc:none", "-d", root.resolve("classes").toString()));
        for (Map.Entry<String, String> sample : samples.entrySet()) {
            Path file = sources.resolve(sample.getKey());
            Files.createDirectories(file.getParent());
            options.add(Files.writeString(file, sample.getValue()).toString());
        }
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, options.toArray(String[]::new))).isZero();
        List<SourceFile> files = new FileSystemSourceLoader().load(sources, file -> true, List.of()).sources();
        assertThat(files).hasSize(4);
        return files;
    }

    public String owner(MethodDeclaration method) {
        TypeDeclaration<?> type = (TypeDeclaration<?>) method.getParentNode().orElseThrow();
        return type.getFullyQualifiedName().orElseThrow();
    }

    @Test
    public void aQualifiedDelegateDoesNotReenterTheWrapperContract(@TempDir Path temp) throws IOException {
        List<SourceFile> sources = load(temp);
        CallGraph graph = CallGraph.of(sources);
        List<MethodCallExpr> calls = sources.stream().flatMap(file -> file.nodesOf(MethodCallExpr.class).stream())
                .filter(call -> call.getNameAsString().equals("send")).toList();
        assertThat(calls).hasSize(4);
        assertThat(calls.stream().map(call -> owner(Types.declaration(call).orElseThrow())))
                .containsExactly("api.Remote.Base", "api.Remote.Base", "facade.View.Base", "facade.View.Base");
        assertThat(calls.stream().map(call -> graph.declarationOf(call).orElseThrow().getSignature().asString()))
                .containsExactly("send(String[])", "send(long)", "send(String[])", "send(long)");
        ProjectUsages uses = ProjectUsages.of(sources);
        assertThat(calls).allSatisfy(call -> assertThat(uses.isMethodDead(graph.declarationOf(call).orElseThrow())).isFalse());
    }

    @Test
    public void resolvesMemberTypesInheritedFromTheEnclosingInterface(@TempDir Path temp) throws IOException {
        List<SourceFile> sources = load(temp);
        CallGraph graph = CallGraph.of(sources);
        List<MethodCallExpr> calls = sources.stream().flatMap(file -> file.nodesOf(MethodCallExpr.class).stream())
                .filter(call -> call.getNameAsString().equals("send")).toList();
        assertThat(calls).allSatisfy(call -> assertThat(graph.targetsOf(call)).hasSize(1));
        assertThat(calls.stream().map(call -> owner(graph.targetsOf(call).getFirst())))
                .containsExactly("api.Client.Sender", "api.Client.Sender", "facade.Adapter.Wrapper", "facade.Adapter.Wrapper");
    }

    @Test
    public void conflictingSuperinterfacesCannotSelectByShortNameAlone() {
        List<SourceFile> sources = RuleTests.project(Map.of(
                "api/Remote.java", API.formatted("api", "Remote"),
                "facade/View.java", API.formatted("facade", "View"),
                "api/Outer.java", """
                        package api;
                        public class Outer implements Remote, facade.View {
                            public abstract class Ambiguous implements Request {}
                        }
                        """));
        SourceFile source = sources.stream().filter(file -> file.path().endsWith("Outer.java")).findFirst().orElseThrow();
        ClassOrInterfaceType usage = source.nodesOf(ClassOrInterfaceType.class).stream()
                .filter(type -> type.getNameAsString().equals("Request")).findFirst().orElseThrow();
        assertThat(ProjectClasses.of(sources).resolve(usage)).isEmpty();
        TypeDeclaration<?> child = usage.findAncestor(TypeDeclaration.class).orElseThrow();
        assertThat(ProjectDeclarations.of(child).ancestors(child)).isEmpty();
    }
}
