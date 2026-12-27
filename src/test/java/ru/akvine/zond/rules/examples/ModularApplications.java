package ru.akvine.zond.rules.examples;


import java.util.List;
import java.util.Map;

public final class ModularApplications {
    private ModularApplications() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                new RuleExample(937,
                        Map.of("src/main/java/shop/Shop.java", """
                        package shop;
                        @org.springframework.modulith.Modulithic
                        public class Shop {}
                        """, "src/main/java/shop/orders/Order.java", """
                        package shop.orders;
                        public class Order { private shop.stock.impl.Stock stock; }
                        """, "src/main/java/shop/stock/impl/Stock.java", """
                        package shop.stock.impl;
                        public class Stock {}
                        """),
                        Map.of("src/main/java/shop/Shop.java", """
                        package shop;
                        @org.springframework.modulith.Modulithic
                        public class Shop {}
                        """, "src/main/java/shop/orders/Order.java", """
                        package shop.orders;
                        public class Order { private shop.stock.impl.Stock stock; }
                        """, "src/main/java/shop/stock/impl/Stock.java", """
                        package shop.stock.impl;
                        public class Stock {}
                        """, "src/main/java/shop/stock/impl/package-info.java", """
                        @org.springframework.modulith.NamedInterface("public")
                        package shop.stock.impl;
                        """)),
                new RuleExample(938,
                        Map.of("src/main/java/shop/Shop.java", """
                        package shop;
                        @org.springframework.modulith.Modulithic
                        public class Shop {}
                        """, "src/main/java/shop/orders/Order.java", """
                        package shop.orders;
                        public class Order { private shop.stock.Stock stock; }
                        """, "src/main/java/shop/stock/Stock.java", """
                        package shop.stock;
                        public class Stock {}
                        """, "src/main/java/shop/orders/package-info.java", """
                        @org.springframework.modulith.ApplicationModule(allowedDependencies = { })
                        package shop.orders;
                        """),
                        Map.of("src/main/java/shop/Shop.java", """
                        package shop;
                        @org.springframework.modulith.Modulithic
                        public class Shop {}
                        """, "src/main/java/shop/orders/Order.java", """
                        package shop.orders;
                        public class Order { private shop.stock.Stock stock; }
                        """, "src/main/java/shop/stock/Stock.java", """
                        package shop.stock;
                        public class Stock {}
                        """, "src/main/java/shop/orders/package-info.java", """
                        @org.springframework.modulith.ApplicationModule(allowedDependencies = {"stock"})
                        package shop.orders;
                        """)),
                new RuleExample(939,
                        Map.of("src/main/java/shop/Shop.java", """
                        package shop;
                        @org.springframework.modulith.Modulithic
                        public class Shop {}
                        """, "src/main/java/shop/orders/Order.java", """
                        package shop.orders;
                        public class Order { private shop.stock.Stock stock; }
                        """, "src/main/java/shop/stock/Stock.java", """
                        package shop.stock;
                        public class Stock {}
                        """, "src/main/java/shop/orders/package-info.java", """
                        @org.springframework.modulith.ApplicationModule(allowedDependencies = {"stock::missing"})
                        package shop.orders;
                        """),
                        Map.of("src/main/java/shop/Shop.java", """
                        package shop;
                        @org.springframework.modulith.Modulithic
                        public class Shop {}
                        """, "src/main/java/shop/orders/Order.java", """
                        package shop.orders;
                        public class Order { private shop.stock.Stock stock; }
                        """, "src/main/java/shop/stock/Stock.java", """
                        package shop.stock;
                        public class Stock {}
                        """, "src/main/java/shop/orders/package-info.java", """
                        @org.springframework.modulith.ApplicationModule(allowedDependencies = {"stock"})
                        package shop.orders;
                        """)),
                new RuleExample(940,
                        Map.of("src/main/java/shop/Shop.java", """
                        package shop;
                        @org.springframework.modulith.Modulithic
                        public class Shop {}
                        """, "src/main/java/shop/orders/Order.java", """
                        package shop.orders;
                        public class Order { private shop.stock.child.Stock stock; }
                        """, "src/main/java/shop/stock/child/Stock.java", """
                        package shop.stock.child;
                        public class Stock {}
                        """, "src/main/java/shop/stock/child/package-info.java", """
                        @org.springframework.modulith.ApplicationModule
                        package shop.stock.child;
                        """),
                        Map.of("src/main/java/shop/Shop.java", """
                        package shop;
                        @org.springframework.modulith.Modulithic
                        public class Shop {}
                        """, "src/main/java/shop/orders/Order.java", """
                        package shop.orders;
                        public class Order { private shop.stock.child.Stock stock; }
                        """, "src/main/java/shop/stock/child/Stock.java", """
                        package shop.stock.child;
                        public class Stock {}
                        """, "src/main/java/shop/stock/child/package-info.java", """
                        @org.springframework.modulith.NamedInterface("child")
                        package shop.stock.child;
                        """)),
                new RuleExample(941,
                        Map.of("src/main/java/shop/Shop.java", """
                        package shop;
                        @org.springframework.modulith.Modulithic
                        public class Shop {}
                        """, "src/main/java/shop/orders/Order.java", """
                        package shop.orders;
                        public class Order { private shop.stock.Stock stock; }
                        """, "src/main/java/shop/stock/Stock.java", """
                        package shop.stock;
                        public class Stock { private shop.orders.Order order; }
                        """),
                        Map.of("src/main/java/shop/Shop.java", """
                        package shop;
                        @org.springframework.modulith.Modulithic
                        public class Shop {}
                        """, "src/main/java/shop/orders/Order.java", """
                        package shop.orders;
                        public class Order { private shop.stock.Stock stock; }
                        """, "src/main/java/shop/stock/Stock.java", """
                        package shop.stock;
                        public class Stock {}
                        """)));
    }
}
