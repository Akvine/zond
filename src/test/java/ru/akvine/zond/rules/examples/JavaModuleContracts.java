package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;
import java.util.Map;

public final class JavaModuleContracts {
    private JavaModuleContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(1107,
                        "src/main/java/module-info.java",
                        "module commerce { requires java.sql; requires static java.sql; }",
                        "module commerce { requires java.sql; }"),
                file(1108,
                        "src/main/java/module-info.java",
                        "module commerce { requires static java.base; }", "module commerce { requires java.base; }"),
                file(1109,
                        "src/main/java/module-info.java",
                        "module commerce { requires commerce; }", "module commerce { requires java.sql; }"),
                new RuleExample(1110,
                        Map.of("src/main/java/module-info.java", "module commerce { exports shop; exports shop to java.sql; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}"),
                        Map.of("src/main/java/module-info.java", "module commerce { exports shop; opens shop to java.sql; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}")),
                new RuleExample(1111,
                        Map.of("src/main/java/module-info.java", "module commerce { exports shop to java.sql, java.sql; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}"),
                        Map.of("src/main/java/module-info.java", "module commerce { exports shop to java.sql, java.logging; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}")),
                new RuleExample(1112,
                        Map.of("src/main/java/module-info.java", "open module commerce { opens shop; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}"),
                        Map.of("src/main/java/module-info.java", "open module commerce {}", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}")),
                new RuleExample(1113,
                        Map.of("src/main/java/module-info.java", "module commerce { uses shop.Port; uses shop.Port; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}"),
                        Map.of("src/main/java/module-info.java", "module commerce { uses shop.Port; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}")),
                new RuleExample(1114,
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl, shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}"),
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}")),
                new RuleExample(1115,
                        Map.of("src/main/java/module-info.java", "module commerce { uses shop.Port; }", "src/main/java/shop/Port.java", "package shop; public enum Port { A }", "src/main/java/shop/Impl.java", "package shop; public class Impl {}"),
                        Map.of("src/main/java/module-info.java", "module commerce { uses shop.Port; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}")),
                new RuleExample(1116,
                        Map.of("src/main/java/module-info.java", "module commerce { exports shops; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}"),
                        Map.of("src/main/java/module-info.java", "module commerce { exports shop; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}")),
                new RuleExample(1117,
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; class Impl implements Port { public Impl() {} }"),
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}")),
                new RuleExample(1118,
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public abstract class Impl implements Port {}"),
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}")),
                new RuleExample(1119,
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port { public Impl(int id) {} }"),
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}")),
                new RuleExample(1120,
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl {}"),
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}")),
                new RuleExample(1121,
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl { public static String provider() { return \"ok\"; } }"),
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port { public static Port provider() { return new Impl(); } }")),
                new RuleExample(1122,
                        Map.of("src/main/java/module-info.java", "module commerce {  }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}", "src/main/java/shop/Client.java", """
                        package shop; import java.util.ServiceLoader;
                        public class Client { public void read() { ServiceLoader.load(Port.class); } }
                        """),
                        Map.of("src/main/java/module-info.java", "module commerce { uses shop.Port; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port {}", "src/main/java/shop/Client.java", """
                        package shop; import java.util.ServiceLoader;
                        public class Client { public void read() { ServiceLoader.load(Port.class); } }
                        """)),
                new RuleExample(1123,
                        Map.of("src/main/java/module-info.java", "module commerce {  }", "src/main/java/shop/Data.java", "package shop; import java.sql.Date; public class Data { public Date date; }"),
                        Map.of("src/main/java/module-info.java", "module commerce { requires java.sql; }", "src/main/java/shop/Data.java", "package shop; import java.sql.Date; public class Data { public Date date; }")),
                new RuleExample(1124,
                        Map.of("src/main/java/module-info.java", "module commerce { requires invoices; }", "src/main/java/shop/Orders.java", "package shop; import billing.Bill; public class Orders { public Bill current; }", "billing/src/main/java/module-info.java", "module invoices { opens billing to commerce; }", "billing/src/main/java/billing/Bill.java", "package billing; public class Bill {}"),
                        Map.of("src/main/java/module-info.java", "module commerce { requires invoices; }", "src/main/java/shop/Orders.java", "package shop; import billing.Bill; public class Orders { public Bill current; }", "billing/src/main/java/module-info.java", "module invoices { exports billing to commerce; }", "billing/src/main/java/billing/Bill.java", "package billing; public class Bill {}")),
                new RuleExample(1125,
                        Map.of("src/main/java/module-info.java", "module commerce {  }", "src/main/java/App.java", "public class App {}"),
                        Map.of("src/main/java/module-info.java", "module commerce {  }", "src/main/java/shop/App.java", "package shop; public class App {}")),
                new RuleExample(1126,
                        Map.of("src/main/java/module-info.java", "module commerce {  }", "build.gradle", "tasks.compileJava.options.release.set(8)"),
                        Map.of("src/main/java/module-info.java", "module commerce {  }", "build.gradle", "tasks.compileJava.options.release.set(11)")),
                new RuleExample(1127,
                        Map.of("src/main/java/module-info.java", "module commerce { requires invoices; requires orders; }", "b/src/main/java/module-info.java", "module invoices { exports billing; }", "c/src/main/java/module-info.java", "module orders { exports billing; }", "b/src/main/java/billing/Invoice.java", "package billing; public class Invoice {}", "c/src/main/java/billing/Order.java", "package billing; public class Order {}"),
                        Map.of("src/main/java/module-info.java", "module commerce { requires invoices; requires orders; }", "b/src/main/java/module-info.java", "module invoices { exports billing; }", "c/src/main/java/module-info.java", "module orders { opens billing; }", "b/src/main/java/billing/Invoice.java", "package billing; public class Invoice {}", "c/src/main/java/billing/Order.java", "package billing; public class Order {}")),
                new RuleExample(1128,
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl { public static Port provider() { return null; } }"),
                        Map.of("src/main/java/module-info.java", "module commerce { provides shop.Port with shop.Impl; }", "src/main/java/shop/Port.java", "package shop; public interface Port {}", "src/main/java/shop/Impl.java", "package shop; public class Impl implements Port { public static Port provider() { return new Impl(); } }")),
                new RuleExample(1129,
                        Map.of("src/main/java/module-info.java", "module commerce { requires invoices; }", "src/main/java/shop/Orders.java", "package shop; import billing.Bill; public class Orders { public void bind() { Bill.class.getModule().addUses(Bill.class); } }", "billing/src/main/java/module-info.java", "module invoices { exports billing; }", "billing/src/main/java/billing/Bill.java", "package billing; public interface Bill {}"),
                        Map.of("src/main/java/module-info.java", "module commerce { requires invoices; }", "src/main/java/shop/Orders.java", "package shop; import billing.Bill; public class Orders { public void bind() { Orders.class.getModule().addUses(Bill.class); } }", "billing/src/main/java/module-info.java", "module invoices { exports billing; }", "billing/src/main/java/billing/Bill.java", "package billing; public interface Bill {}")));
    }
}
