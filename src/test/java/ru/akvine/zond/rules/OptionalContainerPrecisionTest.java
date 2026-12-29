package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.OptionalRuntimePrecisionTest.Route;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.OptionalAliasPrecisionTest.read;

public class OptionalContainerPrecisionTest {
    private static final String LIST = "List<TYPE> rows = new ArrayList<>(List.of(FILLED, FILLED)); ";
    private static final String ARRAY = "TYPE[] rows = new Optional[]{FILLED, FILLED}; ";
    private static final String MAP = "Map<String,TYPE> rows = new HashMap<>(); rows.put(\"a\",FILLED); rows.put(\"b\",FILLED); ";

    public static Route after(String declarations, String setup, String read, String mutation) {
        return read(declarations, setup + "if (" + read + ".isEmpty()) { return null; } " + mutation
                + " return " + read + ".get();");
    }

    @Test
    public void checksSequentialUpdatesUsingTheJdk(@TempDir Path temp) throws Exception {
        List<Route> samples = new ArrayList<>();
        String first = "rows.get(0)";
        for (String action : List.of(
                "List<TYPE> copy; copy = rows; copy.set(0, OPTION);",
                "rows.clear(); rows.add(OPTION);",
                "rows.set(0, EMPTY); rows.set(0, OPTION); rows.set(1, EMPTY);",
                "rows.set(1, OPTION); rows.set(0, rows.get(1));",
                "rows.set(1, OPTION); rows.remove(0);",
                "rows.subList(0, 1).set(0, OPTION);",
                "rows.subList(0, 2).subList(1, 2).set(0, EMPTY); rows.set(0, OPTION);",
                "rows.reversed().set(1, OPTION);",
                "ListIterator<TYPE> cursor = rows.listIterator(); cursor.next(); cursor.set(OPTION);",
                "rows.replaceAll(item -> OPTION);",
                "rows.add(0, OPTION);",
                "Collections.copy(rows, List.of(OPTION));",
                "rows.set(1, OPTION); Collections.swap(rows, 0, 1);",
                "Collections.fill(rows, EMPTY); rows.set(1, OPTION); Collections.reverse(rows);",
                "List.of(OPTION).forEach(item -> rows.set(0, item));")) {
            samples.add(after("", LIST, first, action));
        }
        samples.add(after("", LIST + "Runnable update = () -> rows.set(0, OPTION);", first, "update.run();"));
        samples.add(after("", LIST + "List<TYPE> view = rows.subList(0, 2).reversed();", first, "view.set(1, OPTION);"));
        samples.add(after("", LIST + "java.util.function.Consumer<TYPE> save = v -> rows.set(0, v);",
                first, "List.of(OPTION).forEach(save);"));
        samples.add(after("", LIST + "java.util.function.BiFunction<Integer,TYPE,TYPE> put = rows::set;",
                first, "put.apply(0, OPTION);"));
        samples.add(after("private static void put(List<TYPE> list, TYPE item) { list.set(0, item); }"
                        + " private static void send(TYPE item, List<TYPE> dest) { put(dest, item); }",
                LIST, first, "send(OPTION, rows);"));
        for (String action : List.of(
                "rows.replace(\"a\", OPTION);",
                "rows.putAll(Map.of(\"a\", OPTION));",
                "rows.merge(\"a\", OPTION, (previous, next) -> next);",
                "rows.compute(\"a\", (key, previous) -> OPTION);",
                "rows.computeIfPresent(\"a\", (key, previous) -> OPTION);",
                "rows.put(KEY.equals(\"on\") ? \"b\" : \"a\", EMPTY);",
                "rows.remove(\"a\"); rows.put(\"a\", OPTION);")) {
            samples.add(after("", MAP, "rows.get(\"a\")", action));
        }
        samples.add(after("private static void save(Map<String,TYPE> m, TYPE x) { m.put(\"a\", x); }",
                MAP, "rows.get(\"a\")", "save(rows, OPTION);"));
        samples.add(after("", ARRAY, "rows[0]", "((Object[]) rows)[0] = OPTION;"));
        samples.add(after("", ARRAY, "rows[0]", "Arrays.fill(rows, 0, 1, OPTION);"));
        samples.add(after("", ARRAY, "rows[0]", "System.arraycopy(new Optional[]{OPTION}, 0, rows, 0, 1);"));
        samples.add(after("", ARRAY + "List<TYPE> view = Arrays.asList(rows);", "rows[0]", "view.set(0, OPTION);"));
        samples.add(after("", ARRAY + "List<TYPE> view = Arrays.asList(rows);", "view.get(0)", "rows[0] = OPTION;"));
        samples.add(after("", ARRAY + "int index = 0;", "rows[index]", "index++; rows[index] = OPTION;"));
        samples.add(after("", "java.util.concurrent.atomic.AtomicReference<TYPE> ref = "
                        + "new java.util.concurrent.atomic.AtomicReference<>(FILLED);", "ref.get()", "ref.set(OPTION);"));
        samples.add(after("", "List<TYPE> rows = List.of(FILLED, OPTION); int i = 0;", "rows.get(i)", "i++;"));
        samples.add(after("", "List<TYPE> rows = List.of(OPTION, FILLED); int i = 1;", "rows.get(i)", "--i;"));
        samples.add(new Route("public record Pair(TYPE left, TYPE right) {}", "new Pair(EMPTY, OPTION).right()"));
        samples.add(new Route("public record Entry(TYPE item) { public Entry { Objects.requireNonNull(item); } }",
                "new Entry(OPTION).item()"));
        samples.add(new Route("public record Entry(TYPE item) { public TYPE item() { return OPTION; } }",
                "new Entry(FILLED).item()"));
        samples.add(new Route("public static final class Holder { private final TYPE value;"
                + " public Holder(TYPE value) { this.value = value; value = EMPTY; } public TYPE get() { return value; } }",
                "new Holder(OPTION).get()"));
        samples.add(new Route("public static final class Holder { private final TYPE value;"
                + " public Holder(TYPE value) { this(null, value); } public Holder(String tag, TYPE value) { this.value = value; }"
                + " public TYPE item() { return value; } }", "new Holder(OPTION).item()"));
        String holder = "public static final class Box { public TYPE field = FILLED; public TYPE get() { return field; }"
                + " private void store(TYPE v) { field = v; } public void set(TYPE v) { store(v); } }";
        samples.add(after(holder, "Box box = new Box(); Box copy = box; ", "box.get()", "copy.set(OPTION);"));
        samples.add(after(holder, "Box box = new Box(); Runnable set = () -> box.field = OPTION; ", "box.field", "set.run();"));
        samples.add(after(holder + " private static void store(Box b, TYPE v) { b.field = v; }", "Box box = new Box(); ",
                "box.get()", "store(box, OPTION);"));
        samples.add(read("private static String access(TYPE t) { return t.get(); }",
                "try { return access(EMPTY); } catch (NoSuchElementException e) {"
                        + " NoSuchElementException alias = e; if (ENABLED) { return null; } throw alias; }"));
        samples.add(read("private static String access(TYPE t) { return t.get(); }",
                "try { return access(EMPTY); } catch (NoSuchElementException e) {"
                        + " if (ENABLED) { return null; } throw new NoSuchElementException(\"missing\", e); }"));
        OptionalRuntimePrecisionTest.verify(temp, samples);
    }

    @Test
    public void keepsUnknownInputsAndEscapedReferencesVisible() {
        String code = """
                import java.util.*;
                import java.util.function.Consumer;
                class Reader {
                    public void use(Consumer<List<Optional<String>>> callback, int index, boolean update) {
                        List<Optional<String>> values = new ArrayList<>(List.of(Optional.of("abc"),Optional.empty()));
                        if (values.get(0).isPresent()) { callback.accept(values); values.get(0).get(); }
                        values.get(index).get();
                        if (update) { values.set(0, Optional.of("x")); }
                        values.get(0).get();
                    }
                }
                """;
        assertThat(RuleTests.lines(new OptionalMisuseRule(), code)).containsExactly(6, 7, 9);
    }

    @Test
    public void preservesAliasUpdatesAcrossBranchesAndViews(@TempDir Path temp) throws Exception {
        String read = "rows.get(\"a\")";
        String holder = "public static final class Box { public TYPE field = FILLED; public TYPE item() { return field; } ";
        OptionalRuntimePrecisionTest.verify(temp, List.of(
                after("", LIST, "rows.get(0)", "if (ENABLED) { rows.set(1, EMPTY); } else { rows.set(0, EMPTY); }"),
                after("", MAP, read, "rows.entrySet().forEach(entry -> entry.setValue(OPTION));"),
                after("", MAP, read, "for (Map.Entry<String, TYPE> entry : rows.entrySet()) { entry.setValue(OPTION); }"),
                after("", MAP, read, "rows.compute(\"a\", (key, previous) -> key.equals(\"a\") ? OPTION : FILLED);"),
                after("", ARRAY, "rows[0]", "rows[1] = OPTION; Collections.swap(Arrays.asList(rows), 0, 1);"),
                after(holder + "public void change(TYPE next) { try { field = next; }"
                                + " finally { if (!ENABLED) { field = EMPTY; } } } }",
                        "Box box = new Box();", "box.item()", "box.change(OPTION);"),
                after(holder + "public void change() { if (ENABLED) { return; } field = EMPTY; } }",
                        "Box box = new Box();", "box.field", "box.change();")));
    }

    @Test
    public void doesNotInferTheOutcomeOfUnknownCallbacksOrConditionalWrites() {
        String source = """
                import java.util.*;
                class Checks {
                    public void uncertain(boolean flag) {
                        Map<String, Optional<String>> values = new HashMap<>();
                        values.put("k", Optional.of("known"));
                        values.entrySet().forEach(entry -> { if (flag) { entry.setValue(Optional.empty()); } });
                        values.get("k").get();
                        List<Optional<String>> items = new ArrayList<>(List.of(Optional.of("x")));
                        if (flag) { items.set(0, Optional.empty()); }
                        items.get(0).get();
                    }
                }
                """;
        assertThat(RuleTests.lines(new OptionalMisuseRule(), source)).containsExactly(7, 10);
    }
}
