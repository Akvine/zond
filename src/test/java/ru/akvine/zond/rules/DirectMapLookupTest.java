package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.rules.logical.NullableDereferenceRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class DirectMapLookupTest {
    private final NullableDereferenceRule rule = new NullableDereferenceRule();

    @Test
    public void recoveredTypeAndMissingLibraryDoNotMaskDirectLookup(@TempDir Path directory) throws IOException {
        Files.writeString(directory.resolve("Router.java"), """
                import java.util.Map;
                import missing.Client;
                class Router {
                    private Map<String, `Client`> clients;
                    void init(List<String> known) {
                        known.forEach(id -> clients.put(id, new Client()));
                    }
                    void send(Request request) {
                        Assert.notNull(request.getId(), "id");
                        timer(() -> {
                            clients.get(request.getId()).send();
                            return null;
                        });
                    }
                }
                """);
        LoadResult result = new FileSystemSourceLoader().load(directory, path -> true, List.of());
        assertThat(result.diagnostics()).singleElement().satisfies(diagnostic -> assertThat(diagnostic.recovered()).isTrue());
        assertThat(rule.check(result.sources().getFirst())).extracting(issue -> issue.line()).containsExactly(11);
    }

    @Test
    public void onlyGuardForSameKeyOnRightBranchProtectsLookup() {
        assertThat(RuleTests.lines(rule, """
                class Router {
                    void call(Map<String,Client> clients, String key, String other) {
                        if (clients.containsKey(key)) { clients.get(key).send(); }
                        if (clients.containsKey(other)) { clients.get(key).send(); }
                        if (!clients.containsKey(key)) { clients.get(key).send(); }
                        timer(() -> {
                            if (clients.get(key) == null) { return; }
                            clients.get(key).send();
                        });
                        clients.keySet().forEach(id -> clients.get(id).send());
                        Objects.requireNonNull(clients.get(key)).send();
                    }
                }
                """)).containsExactly(4, 5);
    }

    @Test
    public void initializationHasToReachSameKeyAndSurviveRemoval() {
        assertThat(RuleTests.lines(rule, """
                class Router {
                    void call(Map<String,Client> clients, String key, String other) {
                        clients.put(other, new Client());
                        clients.get(key).send();
                        clients.put(key, new Client());
                        timer(() -> clients.get(key).send());
                        clients.remove(key);
                        clients.get(key).send();
                        clients.computeIfAbsent(key, id -> new Client());
                        clients.get(key).send();
                        Map<String,Client> known = Map.of(key, new Client());
                        known.get(key).send();
                    }
                }
                """)).containsExactly(4, 8);
    }

    @Test
    public void laterRemovalReassignmentOrNullWriteInvalidatesEarlierProof() {
        assertThat(RuleTests.lines(rule, """
                class Router {
                    void call(Map<String,Client> clients, String key, String other, boolean condition) {
                        clients.put(key, new Client());
                        if (condition) {
                            clients.remove(key);
                            clients.get(key).send();
                        }
                        clients.put(key, new Client());
                        key = other;
                        clients.get(key).send();
                        if (clients.containsKey(key)) {
                            clients.remove(key);
                            clients.get(key).send();
                        }
                        clients.put(key, null);
                        clients.get(key).send();
                        if (clients.containsKey(key)) { clients.get(key).send(); }
                        if (clients.get(key) != null) { clients.get(key).send(); }
                        clients.remove(key);
                        if (clients.containsKey(key)) { clients.get(key).send(); }
                    }
                }
                """)).containsExactly(6, 10, 13, 16, 17);
    }

    @Test
    public void helperProofRequiresSameFieldKeyReceiverAndPolarity() {
        assertThat(RuleTests.lines(rule, """
                class Router {
                    private Map<String,Client> items, other;
                    private void validate(String id) { if (!items.containsKey(id)) { throw new Missing(); } }
                    private boolean absent(String id) { return this.items.get(id) == null; }
                    public boolean present(String id) { return items.containsKey(id); }
                    private boolean different(String id) { return other.containsKey(id); }
                    void run(String id, String foreign, Router peer) {
                        if (this.present(id)) { items.get(id).send(); }
                        if (!present(id)) { items.get(id).send(); }
                        if (peer.present(id)) { items.get(id).send(); }
                        if (different(id)) { items.get(id).send(); }
                        if (present(foreign)) { items.get(id).send(); }
                        if (absent(id)) { items.get(id).send(); }
                        if (!absent(id)) { items.get(id).send(); }
                        validate(id);
                        items.get(id).send();
                        items.remove(id);
                        items.get(id).send();
                    }
                }
                """)).containsExactly(9, 10, 11, 12, 13, 18);
    }

    @Test
    public void scheduledRemovalBreaksCheckThenGetGuarantee() {
        String program = """
                class Router {
                    private ConcurrentMap<String,Client> items;
                    public boolean present(String id) { return items.containsKey(id); }
                    void run(String id) { if (present(id)) { items.get(id).send(); } }
                    @Scheduled void clean() { items.entrySet().removeIf(entry -> expired(entry)); }
                }
                """;
        assertThat(RuleTests.lines(rule, program)).containsExactly(4);
        assertThat(RuleTests.lines(rule, program.replace("@Scheduled", ""))).isEmpty();
    }

    @Test
    public void privateMethodReferenceOnlyReceivesKnownKeysWhenEveryKeyWasInserted() {
        String program = """
                class Router {
                    private Map<String,Client> items;
                    private List<String> keys;
                    @PostConstruct void init() { keys.forEach(id -> { items.put(id, new Client()); }); }
                    void close() { keys.forEach(this::stop); }
                    private void stop(String key) { items.get(key).close(); }
                }
                """;
        assertThat(RuleTests.lines(rule, program)).isEmpty();
        assertThat(RuleTests.lines(rule, program.replace("items.put", "if (enabled) items.put"))).containsExactly(6);
        assertThat(RuleTests.lines(rule, program.replace("keys.forEach(this", "stop(unknown); keys.forEach(this")))
                .containsExactly(6);
    }

    @Test
    public void nonMapAndProjectNamesakeAreNotMapLookups() {
        assertThat(RuleTests.lines(rule, """
                class Map { Client get(String key) { return new Client(); } }
                class Router {
                    void call(Map lookup, List<String> names, int index, String key) {
                        lookup.get(key).send();
                        names.get(index).length();
                    }
                }
                """)).isEmpty();
    }
}
