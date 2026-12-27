package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class HttpClientContracts {
    private HttpClientContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(989, """
                        @FeignClient("shop") @RequestMapping("/orders")
                        interface Orders { @GetMapping("/latest") String get(); }
                        """,
                        "@FeignClient(\"shop\") @RequestMapping(\"/orders\")",
                        "@FeignClient(name=\"shop\", path=\"/orders\")"),
                change(990, """
                        @FeignClient(name="shop") interface Orders {
                            @GetMapping({"/orders", "/all"}) String get();
                        }
                        """,
                        "{\"/orders\", \"/all\"}", "\"/orders\""),
                change(991, """
                        @FeignClient(name="shop") interface Orders {
                            @RequestMapping(path="/orders", method={RequestMethod.PUT, RequestMethod.POST}) void send();
                        }
                        """,
                        "{RequestMethod.PUT, RequestMethod.POST}", "RequestMethod.POST"),
                change(992, """
                        @FeignClient(name="shop") interface Orders {
                            @PostMapping("/order") void save(@RequestBody Order order, String source);
                        }
                        """,
                        "String source", "@RequestHeader(\"X-Source\") String source"),
                change(993, """
                        @FeignClient(name="shop") interface Orders {
                            @GetMapping("/items") String list(@RequestParam Map<String, String> query, @RequestParam Map<String, String> tags);
                        }
                        """,
                        "@RequestParam Map<String, String> tags", "@RequestHeader Map<String, String> tags"),
                change(994, """
                        @FeignClient(name="shop") interface Orders {
                            String latest();
                        }
                        """,
                        "String latest();", "@GetMapping(\"/latest\") String latest();"));
    }
}
