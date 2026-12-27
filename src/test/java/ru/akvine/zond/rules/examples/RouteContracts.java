package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class RouteContracts {
    private RouteContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(956, """
                        @RestController @RequestMapping("/tenants/{id}")
                        class Orders {
                            @GetMapping("/orders/{id}") public String get() { return "ok"; }
                        }
                        """,
                        "tenants/{id}", "tenants/{tenant}"),
                change(957, """
                        @RestController
                        class Orders {
                            @GetMapping("/orders/{id}")
                            public String get(@PathVariable(value="id", name="order") long id) { return "ok"; }
                        }
                        """,
                        "name=\"order\"", "name=\"id\""),
                change(958, """
                        @RestController
                        class Orders {
                            @GetMapping("/orders") @PostMapping("/orders")
                            public String list() { return "ok"; }
                        }
                        """,
                        "@GetMapping(\"/orders\") @PostMapping(\"/orders\")",
                        "@RequestMapping(path=\"/orders\", method={RequestMethod.GET, RequestMethod.POST})"),
                change(959, """
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.servlet.config.annotation.*;
                        @RestController @EnableWebMvc
                        class Items implements WebMvcConfigurer {
                            @Override public void configureApiVersioning(ApiVersionConfigurer config) {
                                config.useRequestHeader("Api-Version");
                            }
                            @GetMapping(path="/api/orders", version="beta")
                            public String list() { return "items"; }
                        }
                        """,
                        "version=\"beta\"", "version=\"1.1+\""),
                change(960, """
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.servlet.config.annotation.*;
                        @RestController @EnableWebMvc
                        class Items implements WebMvcConfigurer {
                            @Override public void configureApiVersioning(ApiVersionConfigurer config) {
                                config.addSupportedVersions("1");
                            }
                            @GetMapping(path="/api/orders", version="1")
                            public String list() { return "items"; }
                        }
                        """,
                        "config.addSupportedVersions", "config.useQueryParam(\"version\").addSupportedVersions"),
                change(961, """
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.servlet.config.annotation.*;
                        @RestController @EnableWebMvc
                        class Items implements WebMvcConfigurer {
                            @Override public void configureApiVersioning(ApiVersionConfigurer config) {
                                config.useRequestHeader("Api-Version").setDefaultVersion("1").setVersionRequired(true);
                            }
                            @GetMapping(path="/api/orders", version="1")
                            public String list() { return "items"; }
                        }
                        """,
                        "setVersionRequired(true)", "setVersionRequired(false)"),
                change(962, """
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.servlet.config.annotation.*;
                        @RestController @EnableWebMvc
                        class Items implements WebMvcConfigurer {
                            @Override public void configureApiVersioning(ApiVersionConfigurer config) {
                                config.usePathSegment(2);
                            }
                            @GetMapping(path="/api/{v}", version="1")
                            public String list() { return "items"; }
                        }
                        """,
                        "usePathSegment(2)", "usePathSegment(1)"),
                change(963, """
                        import org.springframework.web.bind.annotation.*;
                        import org.springframework.web.servlet.config.annotation.*;
                        @RestController @EnableWebMvc
                        class Items implements WebMvcConfigurer {
                            @Override public void configureApiVersioning(ApiVersionConfigurer config) {
                                config.useRequestHeader("Api-Version").detectSupportedVersions(false).addSupportedVersions("2");
                            }
                            @GetMapping(path="/api/orders", version="1")
                            public String list() { return "items"; }
                        }
                        """,
                        "addSupportedVersions(\"2\")", "addSupportedVersions(\"1\", \"2\")"));
    }
}
