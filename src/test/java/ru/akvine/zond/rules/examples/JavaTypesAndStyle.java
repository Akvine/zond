package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.method;
import static ru.akvine.zond.rules.examples.RuleExample.pair;

import java.util.List;
import java.util.Map;

public final class JavaTypesAndStyle {
    private JavaTypesAndStyle() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                method(676,
                        "CompletionStage<String> value(Exception error)",
                        "java.util.concurrent.CompletableFuture.failedFuture(error); return previous;",
                        "return java.util.concurrent.CompletableFuture.failedFuture(error);"),
                method(677, "long unsigned(int value)", "return value & 0xFFFFFFFF;", "return value & 0xFFFFFFFFL;"),
                change(678,
                        "class Meter { private int count; public int size() { return size(); } }",
                        "return size();", "return count;"),
                change(679, """
                        class Name {
                            private String label;
                            public Name(String label) { if (this.label == null) { throw new IllegalArgumentException(); } this.label = label; }
                        }
                        """,
                        "if (this.label", "if (label"),
                change(680, """
                        import java.util.Objects;
                        class Label {
                            private String use(String code) { return Objects.requireNonNull(code); }
                            public String label(String code) { if (code == null) { return use(code); } else { return "other"; } }
                        }
                        """,
                        "code == null", "code != null"),
                change(681, """
                        class Text {
                            public String write(String name) { StringBuffer text = new StringBuffer(); text.append(name); return text.toString(); }
                        }
                        """,
                        "StringBuffer", "StringBuilder"),
                change(682,
                        "class Batches { public static enum Mode { QUICK, FULL } }",
                        "public static enum", "public enum"),
                change(683,
                        "class Bucket<T> { private T item; public <T> T first(List<T> src) { return src.get(0); } }",
                        "public <T> T first(List<T>", "public <E> E first(List<E>"),
                change(684,
                        "class Basket { public class Line { private int quantity; public int quantity() { return quantity; } } }",
                        "public class Line", "public static class Line"),
                change(685,
                        "abstract class Client { public Client(String url) { validate(url); } }",
                        "public Client", "protected Client"),
                change(686, """
                        class Report {
                            private String title;
                            public Report(String title) { this.title = title; }
                            public String title() { return title; }
                        }
                        """,
                        "private String title", "private final String title"),
                change(687,
                        "public class Palette { int[] entries = new int[24]; }",
                        "int[] entries", "private int[] entries"),
                change(688, """
                        import java.util.*;
                        public class Registry { public ArrayList<String> names = new ArrayList<>(); public int size() { return names.size(); } }
                        """,
                        "public ArrayList", "public List"),
                change(689, """
                        class Range {
                            private int start;
                            private int end;
                            public Range(int start, int end) { this.start = start; this.end = start; }
                        }
                        """,
                        "this.end = start", "this.end = end"),
                change(690, """
                        class Series {
                            private int[] data;
                            public Series(int[] data) { int[] copy = data.clone(); this.data = data; }
                        }
                        """,
                        "this.data = data;", "this.data = copy;"),
                change(691, """
                        class Box {
                            private List<Row> rows;
                            public List<Row> rows() { if (rows == null) { rows = new ArrayList<>(); } return rows; }
                            public void add(Row value) { rows.add(value); }
                        }
                        """,
                        "rows.add(value)", "rows().add(value)"),
                pair(692, """
                        class Delivery {
                            public Runnable shipment() { return new Runnable() {
                                public void run() {
                                    readHeader();
                                    parseAddress();
                                    readUser();
                                    resolveAccount();
                                    readProducts();
                                    applyPrices();
                                    applyTax();
                                    applyDiscounts();
                                    issueInvoice();
                                    reserve();
                                    writeLedger();
                                    pack();
                                    label();
                                    moveToWarehouse();
                                    notifyCourier();
                                    updateStatus();
                                    updateBilling();
                                    storeReceipt();
                                    notifyShop();
                                    notifyBuyer();
                                    trackShipment();
                                    saveHistory();
                                }
                            }; }
                        }
                        """,
                        """
                        class Delivery {
                            public Runnable shipment() { return new ShippingJob(); }
                            public class ShippingJob implements Runnable {
                                public void run() {
                                    readHeader();
                                    parseAddress();
                                    readUser();
                                    resolveAccount();
                                    readProducts();
                                    applyPrices();
                                    applyTax();
                                    applyDiscounts();
                                    issueInvoice();
                                    reserve();
                                    writeLedger();
                                    pack();
                                    label();
                                    moveToWarehouse();
                                    notifyCourier();
                                    updateStatus();
                                    updateBilling();
                                    storeReceipt();
                                    notifyShop();
                                    notifyBuyer();
                                    trackShipment();
                                    saveHistory();
                                }
                            }
                        }
                        """),
                change(693, "class Rows<K, V> { private List<V> values; }", "Rows<K, V>", "Rows<V>"),
                change(694, """
                        import java.util.*;
                        class Users { private final ArrayList<User> users = new ArrayList<User>(); }
                        """,
                        "new ArrayList<User>()", "new ArrayList<>()"),
                change(695,
                        "class Sums { static public int add(int left, int right) { return left + right; } }",
                        "static public", "public static"),
                change(696, "class Schedule { private int days[]; }", "int days[]", "int[] days"),
                new RuleExample(697,
                        Map.of("src/main/java/shop/Box.java", """
                        class Box {
                            public static class Part { private Part() {} }
                            public Part make() { return new Part(); }
                        }
                        """, "build.gradle", """
                        plugins { id "java" }
                        targetCompatibility = 8
                        """),
                        Map.of("src/main/java/shop/Box.java", """
                        class Box {
                            public static class Part { private Part() {} }
                            public Part make() { return new Part(); }
                        }
                        """, "build.gradle", """
                        plugins { id "java" }
                        targetCompatibility = 17
                        """)),
                method(698,
                        "void apply(Order order)",
                        "if (order == null) { throw new NullPointerException(); }",
                        "if (order == null) { throw new NullPointerException(\"order\"); }"),
                method(699, "int split(String line)", "return line.indexOf(\",\");", "return line.indexOf(',');"),
                method(700,
                        "String read(java.util.Map<String, String> labels)",
                        "String name = labels.get(\"name\").trim(); if (name == null) { return \"?\"; } return name;",
                        "String name = labels.get(\"name\"); if (name == null) { return \"?\"; } return name.trim();"),
                change(701, """
                        class Owner { public int id; }
                        class Row {
                            private int id;
                            public boolean equals(Object input) {
                                if (input == null || input.getClass() != getClass()) { return false; }
                                return id == ((Owner) input).id;
                            }
                        }
                        """,
                        "((Owner) input)", "((Row) input)"),
                new RuleExample(702,
                        Map.of("library/remote/Store.java", """
                        package remote;
                        public class Store { public String name(int id) { return String.valueOf(id); } }
                        """, "src/main/java/shop/Orders.java", """
                        import remote.Store;
                        class Orders { public String name(Store store) { return (String) store.name(4); } }
                        """),
                        Map.of("library/remote/Store.java", """
                        package remote;
                        public class Store { public String name(int id) { return String.valueOf(id); } }
                        """, "src/main/java/shop/Orders.java", """
                        import remote.Store;
                        class Orders { public String name(Store store) { return store.name(4); } }
                        """)),
                method(703,
                        "int select(boolean fast, int a, int b)",
                        "return fast ? a : b & 31;", "return (fast ? a : b) & 31;"),
                change(704,
                        "class Printer { private String label; public void rename(String label) { label = label.trim(); } }",
                        "label = label.trim()", "this.label = label.trim()"),
                change(705, """
                        import java.util.*;
                        class Rows {
                            protected final List<String> rows = new ArrayList<>();
                            public void add(String row) { rows.add(row); }
                            public int size() { return rows.size(); }
                        }
                        """,
                        "protected final", "private final"),
                change(706, """
                        class Text {
                            private String words(String label) throws java.io.IOException { return label.trim(); }
                        }
                        """,
                        " throws java.io.IOException", ""),
                method(707,
                        "double norm(float x, float y)",
                        "return Math.sqrt(x * x + y * y);", "return Math.sqrt((double) x * x + (double) y * y);"));
    }
}
