package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.CollectionViewRule;
import ru.akvine.zond.rules.logical.KeyWithoutEqualsRule;
import ru.akvine.zond.rules.logical.MutableKeyClassRule;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class CollectionIdentityPrecisionTest {
    @TempDir
    public Path work;

    @Test
    public void clearingBackingCollectionChangesUnmodifiableResult() {
        List<Integer> source = new ArrayList<>(List.of(1, 2));
        List<Integer> view = Collections.unmodifiableList(source);
        List<Integer> snapshot = List.copyOf(source);
        source.clear();
        assertThat(view).isEmpty();
        assertThat(snapshot).containsExactly(1, 2);
        String code = """
                class Views {
                    public List<User> take(List<User> rows) {
                        List<User> view = Collections.unmodifiableList(rows);
                        rows.clear();
                        return view;
                    }
                    public Map<Key, User> take(Map<Key, User> rows) {
                        Map<Key, User> view = java.util.Collections.unmodifiableMap(rows);
                        Map<Key, User> same = rows;
                        same.clear();
                        return view;
                    }
                }
                """;
        assertThat(RuleTests.lines(new CollectionViewRule(), code)).containsExactly(4, 10);
        assertThat(RuleTests.lines(new CollectionViewRule(), code.replace("Collections.unmodifiableList", "List.copyOf")
                .replace("java.util.Collections.unmodifiableMap", "Map.copyOf"))).isEmpty();
    }

    @Test
    public void viewsHaveToReferToTheSameListAndStillBeUsedOnThisPath() {
        String code = """
                class Views {
                    public int read(List<Item> list, List<Item> other, boolean closing) {
                        List<Item> first = list.subList(0, 3);
                        if (closing) { list.clear(); return 0; }
                        other.clear();
                        Runnable later = () -> list.clear();
                        int n = first.size();
                        list.clear();
                        return n;
                    }
                    public List<Item> current(List<Item> list) {
                        List<Item> view = Collections.unmodifiableList(list);
                        list = new ArrayList<>();
                        list.clear();
                        return view;
                    }
                    public List<Item> replaced(List<Item> list, List<Item> other) {
                        List<Item> view = list.subList(0, 1);
                        list.clear();
                        view = other;
                        return view;
                    }
                    public List<Item> intendedLiveView(List<Item> list) {
                        List<Item> view = Collections.unmodifiableList(list);
                        list.add(new Item());
                        return view;
                    }
                }
                """;
        assertThat(RuleTests.lines(new CollectionViewRule(), code)).isEmpty();
    }

    @Test
    public void ignoresNonKeyArgumentsAndOrdinaryCollectionsWithTheSameElementClass() {
        String type = "class Key { private int x; } ";
        String code = "class Table { Map<Key, String> labels; List<Key> rows; public void run() { rows.add(new Key()); } }";
        assertThat(RuleTests.checkProject(new KeyWithoutEqualsRule(), Map.of("Table.java", type + code))).isEmpty();
        assertThat(RuleTests.checkProject(new KeyWithoutEqualsRule(), Map.of("Table.java",
                type + code.replace("rows.add(new Key())", "labels.get(new Key())")))).hasSize(1);
        assertThat(RuleTests.checkProject(new KeyWithoutEqualsRule(), Map.of("Table.java",
                type + code.replace("rows.add(new Key())", "Key lookup = new Key(); labels.get(lookup)")))).hasSize(1);
    }

    @Test
    public void lombokKeyContractIsSharedByDefinitionAndMutationChecks() {
        String key = """
                @Data @EqualsAndHashCode(onlyExplicitlyIncluded = true)
                class Key { @EqualsAndHashCode.Include private final int id; private int count; }
                class Table { private final Map<Key, String> rows = new HashMap<>(); }
                """;
        assertThat(RuleTests.checkProject(new MutableKeyClassRule(), Map.of("Key.java", key))).isEmpty();
        assertThat(RuleTests.checkProject(new MutableKeyClassRule(),
                Map.of("Key.java", key.replace("final int id", "int id")))).hasSize(1);
    }

    @Test
    public void repositoryElementRetainsItsTypeThroughStreamOperationsAndPages() throws IOException {
        String list = "List<Entry> findAll();";
        String read = "catalog.findAll().stream().filter(this::ready).map(item -> item.getOwner().getName()).toList();";
        assertThat(mappings(list, read)).hasSize(1);
        assertThat(mappings("@EntityGraph(attributePaths = \"owner\") " + list, read)).isEmpty();
        assertThat(mappings(list, read.replace("getName()", "getId()"))).isEmpty();
        assertThat(mappings("", read)).hasSize(1);
        assertThat(mappings("Page<Entry> findAll(Pageable p);",
                read.replace("findAll()", "findAll(page).getContent()"))).hasSize(1);
        assertThat(mappings("List<EntryDto> findAllProjectedBy();",
                read.replace("findAll()", "findAllProjectedBy()"))).isEmpty();
        assertThat(mappings(list, read.replace(".filter(this::ready)", ".map(this::convertToDto)"))).isEmpty();
    }

    private List<Violation> mappings(String method, String query) throws IOException {
        return RuleExampleRunner.check(new LazyRelationInMappingRule(), Map.of(
                "Entry.java", "@Entity class Entry { @Id long id; @ManyToOne(fetch=FetchType.LAZY) Owner owner; }",
                "EntryDto.java", "class EntryDto { private OwnerDto owner; }",
                "Catalog.java", "interface Catalog extends JpaRepository<Entry, Long> { " + method + " }",
                "Export.java", "class Export { Catalog catalog; public void run(Pageable page) { " + query + " } }"), work);
    }
}
