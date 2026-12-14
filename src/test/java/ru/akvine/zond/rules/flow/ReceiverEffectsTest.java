package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Nodes;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.NULL_DEREFERENCE;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE;

public class ReceiverEffectsTest {
    @Test
    public void secondReadConsumesTheSameSessionWhileALocalSnapshotIsStable(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("SessionCase.java"), """
                package sample;

                public final class SessionCase {
                    public static final class Session {
                        private String token = "ok";
                        public String token() {
                            String result = token;
                            token = null;
                            return result;
                        }
                        public String readOnly() { return token; }
                    }
                    private final Session session = new Session();
                    public Session session() { return session; }
                    public Session fresh() { return new Session(); }

                    public static int twice(SessionCase holder) {
                        if (holder.session().token() != null) {
                            return holder.session().token().length();
                        }
                        return 0;
                    }
                    public static int once(SessionCase holder) {
                        String token = holder.session().token();
                        if (token != null) {
                            return token.length();
                        }
                        return 0;
                    }
                    public static int alias(SessionCase holder) {
                        Session copy = holder.session();
                        copy.token();
                        return holder.session().readOnly().length();
                    }
                    public static int separate(SessionCase first, SessionCase second) {
                        first.session().token();
                        return second.session().readOnly().length();
                    }
                    public static int independent(SessionCase holder) {
                        holder.fresh().token();
                        return holder.fresh().token().length();
                    }
                    public static int pure(SessionCase holder) {
                        if (holder.session().readOnly() != null) {
                            return holder.session().readOnly().length();
                        }
                        return 0;
                    }
                }
                """);
        List<SourceFile> sources = new FileSystemSourceLoader().load(root, p -> true, List.of(), 1).sources();
        List<FlowAnalysis.Located> errors = FlowAnalysis.of(sources).findings(Set.of(NULL_DEREFERENCE, POSSIBLE_NULL_DEREFERENCE));
        assertThat(errors).extracting(error -> Nodes.enclosingCallable(error.finding().node())
                        .map(MethodDeclaration.class::cast).orElseThrow().getNameAsString())
                .containsExactlyInAnyOrder("twice", "alias");
        assertThat(errors).allMatch(error -> error.finding().kind() == NULL_DEREFERENCE);
    }

    @Test
    public void invalidationFollowsAliasesInBothDirectionsAndTerminatesOnCycles() {
        FlowState state = new FlowState();
        state.heap.allocate("holder", "Holder", -1, null);
        state.heap.allocate("session", "Session", -1, null);
        state.heap.allocate("other", "Holder", -1, null);
        state.heap.store("holder", "session", FlowValue.unknown(), null, "session", null);
        state.heap.store("session", "holder", FlowValue.unknown(), null, "holder", null);
        state.heap.alias("alias", "session");
        FlowValue present = FlowValue.notNull("checked", null);
        state.learn("holder.session().getName()", present, Set.of("holder"));
        state.learn("session.getName()", present, Set.of("session"));
        state.learn("other.session().getName()", present, Set.of("other"));
        state.forgetFactsOf("alias");
        assertThat(state.fact("holder.session().getName()")).isNull();
        assertThat(state.fact("session.getName()")).isNull();
        assertThat(state.fact("other.session().getName()")).isSameAs(present);
    }

    @Test
    public void replacedFieldNoLongerDependsOnTheOldChild() {
        FlowState state = new FlowState();
        state.heap.allocate("holder", "Holder", -1, null);
        state.heap.allocate("replacement", "Session", -1, null);
        state.heap.alias("old", "holder.session");
        state.heap.store("holder", "session", FlowValue.unknown(), null, "replacement", null);
        state.learn("holder.session().getName()", FlowValue.notNull("checked", null), Set.of("holder"));
        state.forgetFactsOf("old");
        assertThat(state.fact("holder.session().getName()")).isNotNull();
        state.forgetFactsOf("replacement");
        assertThat(state.fact("holder.session().getName()")).isNull();
    }
}
