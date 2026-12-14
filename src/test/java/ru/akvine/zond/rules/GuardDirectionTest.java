package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.NullableDereferenceRule;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

class GuardDirectionTest {
    @Test
    public void optionalReturnedByGetterSupportsDerivedAndStreamGuards(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("Person.java"), """
                import java.util.List;
                import java.util.Optional;
                class Person {
                    Optional<String> email() { return Optional.empty(); }
                    Optional<String> phone() { return Optional.empty(); }
                    void notify(List<Person> people, Person person) {
                        if (person.email().filter(String::isBlank).isPresent()) use(person.email().get());
                        if (person.email().filter(String::isBlank).isEmpty()) use(person.email().get());
                        people.stream().filter(p -> p.email().isPresent() && !p.phone().isEmpty())
                                .map(item -> item.email().get());
                        people.stream().filter(p -> p.phone().isPresent()).map(p -> p.email().get());
                        people.stream().filter(p -> p.email().isEmpty()).map(p -> p.email().get());
                        people.stream().filter(p -> p.email().isPresent()).map(p -> person).map(p -> p.email().get());
                    }
                    void use(String value) {}
                }
                """);
        SourceFile source = new FileSystemSourceLoader().load(dir).sources().getFirst();
        assertThat(new OptionalMisuseRule().check(source)).extracting(Violation::line).containsExactly(8, 11, 12, 13);
    }

    @Test
    public void loopConditionAlsoGuardsTheUpdateAndOnlyTheRightFilterCounts() {
        assertThat(RuleTests.lines(new OptionalMisuseRule(), """
                class Chain {
                    void visit(Optional<Item> root, List<Optional<Item>> items, Optional<Item> other) {
                        for (Optional<Item> next = root; next.isPresent(); next = next.get().parent()) {
                            use(next.get());
                        }
                        items.stream().filter(item -> other.isPresent()).map(item -> item.get());
                        items.stream().filter(item -> !item.isEmpty()).map(item -> item.get());
                        root.ifPresent(it -> use(root.get()));
                        root.ifPresentOrElse(it -> use(root.get()), () -> use(root.get()));
                    }
                }
                """)).containsExactly(6, 9);
    }

    @Test
    public void absenceOfEmptyElementsProtectsOnlyTheCheckedCollection() {
        assertThat(RuleTests.lines(new OptionalMisuseRule(), """
                class Results {
                    void read(List<Optional<String>> items, List<Optional<String>> others) {
                        if (items.stream().anyMatch(Optional::isEmpty)) return;
                        use(items.get(0).get());
                        use(others.get(0).get());
                    }
                    void partial(List<Optional<String>> items) {
                        if (items.stream().anyMatch(Optional::isPresent)) use(items.get(0).get());
                    }
                    void changed(List<Optional<String>> items) {
                        if (!items.stream().allMatch(Optional::isPresent)) return;
                        use(items.get(0).get());
                        items.set(0, Optional.empty());
                        use(items.get(0).get());
                    }
                }
                """)).containsExactly(5, 8, 14);
    }

    @Test
    public void optionalCheckMustGuaranteePresenceOnThePathToGet() {
        assertThat(RuleTests.lines(new OptionalMisuseRule(), """
                class Lookup {
                    void run(Optional<String> item, boolean enabled) {
                        if (item.isEmpty()) use(item.get());
                        if (enabled || item.isPresent()) use(item.get());
                        if (!item.isEmpty() && enabled) use(item.get());
                        if (item.isEmpty() || item.get().isBlank()) log();
                        if (item.isPresent() || item.get().isBlank()) log();
                        use(item.isPresent() ? item.get() : "");
                        use(item.isPresent() ? "" : item.get());
                        boolean absent = item.isEmpty();
                        if (absent) return;
                        use(item.get());
                    }
                    String missing(Optional<String> item) {
                        if (item.isPresent()) return "known";
                        return item.get();
                    }
                }
                """)).containsExactly(3, 4, 7, 9, 16);
    }

    @Test
    public void onlyPresenceOfADerivedValueProvesPresenceOfTheOriginal() {
        assertThat(RuleTests.lines(new OptionalMisuseRule(), """
                class Lookup {
                    void run(Optional<User> user) {
                        Optional<String> name = user.map(User::name);
                        if (name.isPresent()) use(user.get());
                        if (name.isEmpty()) use(user.get());
                        if (user.filter(User::active).isPresent()) use(user.get());
                        if (user.filter(User::active).isEmpty()) use(user.get());
                    }
                }
                """)).containsExactly(5, 7);
    }

    @Test
    public void mapChecksMustCoverTheSameKeyOnTheRightBranch() {
        assertThat(RuleTests.lines(new NullableDereferenceRule(), """
                class Cache {
                    void run(Map<String, String> values, String key) {
                        if (values.containsKey("other")) {
                            String raw = values.get(key);
                            raw.trim();
                        }
                        if (!values.containsKey(key)) {
                            String missing = values.get(key);
                            missing.trim();
                        }
                        if (values.containsKey(key)) {
                            String valid = values.get(key);
                            valid.trim();
                        }
                    }
                }
                """)).containsExactly(5, 9);
    }

    @Test
    public void laterAssignmentOrAnUnrelatedNullCheckDoesNotProtectTheUse() {
        assertThat(RuleTests.lines(new NullableDereferenceRule(), """
                class Endpoint {
                    void run(Request req, boolean debug) {
                        String a = req.getHeader("a");
                        if (a != null) log(a.trim());
                        use(a.length());
                        String b = req.getHeader("b");
                        if (b == null) log("missing");
                        use(b.trim());
                        String c = req.getHeader("c");
                        use(c.trim());
                        c = "new";
                        String d = req.getHeader("d");
                        if (debug || d != null) use(d.trim());
                        String e = req.getHeader("e");
                        if (Objects.isNull(e) || e.isBlank()) return;
                        use(e.trim());
                        String f = req.getHeader("f");
                        if (f == null) f = "default";
                        use(f.trim());
                        String g = req.getHeader("g");
                        Objects.nonNull(g);
                        use(g.trim());
                    }
                }
                """)).containsExactly(5, 8, 10, 13, 22);
    }

    @Test
    public void instanceOfProtectsOnlyTheMatchingBranchAndSurvivingAlternatives() {
        assertThat(RuleTests.lines(new NullableDereferenceRule(), """
                class Handler {
                    void run(Optional<Object> node) {
                        Object owner = node.orElse(null);
                        if (owner instanceof String s) { use(s); }
                        else if (owner instanceof Long l) { use(l); }
                        else return;
                        use(owner.toString());
                        Object second = node.orElse(null);
                        if (!(second instanceof Number)) return;
                        use(second.toString());
                        Object third = node.orElse(null);
                        if (!(third instanceof String)) use(third.toString());
                    }
                }
                """)).containsExactly(12);
    }

    @Test
    public void assertionAndShortCircuitChecksProtectOnlyTheProvenValue() {
        assertThat(RuleTests.lines(new NullableDereferenceRule(), """
                class Cache {
                    void run(Map<String, String> m) {
                        String first = m.get("a");
                        Objects.requireNonNull(first);
                        use(first.trim());
                        String second = m.get("b");
                        if (second == null || second.trim().isEmpty()) return;
                        use(second.trim());
                        String third = m.get("c");
                        if (third != null || third.trim().isEmpty()) log();
                        String last = m.get("d");
                        if (Objects.nonNull(last) && !last.isBlank()) use(last.trim());
                    }
                }
                """)).containsExactly(10);
    }
}
