package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.pair;

import java.util.List;

public final class IteratorContracts {
    private IteratorContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(1226, """
                        import java.util.*;
                        class Batch {
                            public void run(ListIterator<String> reader) {
                                if (reader.hasNext()) { reader.previous(); }
                            }
                        }
                        """,
                        "hasNext()", "hasPrevious()"),
                change(1227, """
                        import java.util.*;
                        class Batch {
                            public void run() {
                                ListIterator<String> reader = new ArrayList<>(List.of("x")).listIterator();
                                reader.next();
                                reader.remove();
                                reader.set("y");
                            }
                        }
                        """,
                        "reader.remove();", "reader.set(\"x\");"),
                change(1228, """
                        import java.util.*;
                        class Batch {
                            public void run() {
                                ListIterator<String> reader = Arrays.asList("x", "y").listIterator();
                                reader.next();
                                reader.add("item");
                            }
                        }
                        """,
                        "reader.add", "reader.set"),
                change(1229, """
                        import java.util.*;
                        class Batch {
                            public void run(ArrayList<String> lines) {
                                Iterator<String> it = lines.iterator();
                                lines.clear();
                                if (it.hasNext()) { it.next(); }
                            }
                        }
                        """,
                        "lines.iterator()", "new ArrayList<>(lines).iterator()"),
                change(1230, """
                        import java.util.*;
                        class Batch {
                            public void run() {
                                List.of("a", "b").listIterator(3);
                            }
                        }
                        """,
                        "listIterator(3)", "listIterator(2)"),
                change(1231, """
                        import java.util.*;
                        class Batch {
                            public void run(Enumeration<String> entries) {
                                entries.nextElement();
                            }
                        }
                        """,
                        "entries.nextElement();", "if (entries.hasMoreElements()) { entries.nextElement(); }"),
                pair(1232, """
                        import java.util.*;
                        class Batch {
                            public void run(List<String> items) {
                                while (items.iterator().hasNext()) {
                                    System.out.println(items.iterator().next());
                                }
                            }
                        }
                        """,
                        """
                        import java.util.*;
                        class Batch {
                            public void run(List<String> items) {
                                Iterator<String> cursor = items.iterator();
                                while (cursor.hasNext()) {
                                    System.out.println(cursor.next());
                                }
                            }
                        }
                        """));
    }
}
