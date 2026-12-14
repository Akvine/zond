package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.InvalidMappingPathRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class MapStructPathsPrecisionTest {
    public List<Integer> lines(Map<String, String> files) {
        List<SourceFile> sources = RuleTests.project(files);
        ScanContext context = new ScanContext(Path.of("."), sources, List.of(), List.of());
        return new InvalidMappingPathRule().checkContext(context).stream().map(Violation::line).sorted().toList();
    }

    @Test
    public void checksBothSidesOfAnUpdateWithSeveralSourcesAndAContext() {
        String code = """
                @Data class User { String name; }
                @Data class Address { String city; }
                @Data class Target { String label; String place; }
                @Mapper interface Update {
                    @Mappings({
                        @Mapping(source="owner.name",target="label"),
                        @Mapping(source="address.town",target="place"),
                        @Mapping(source="address.city",target="missing"),
                        @Mapping(target="ignored",ignore=true)
                    })
                    void apply(User owner, Address address, @MappingTarget Target target, @Context Locale locale);
                }
                """;
        assertThat(lines(Map.of("Update.java", code))).containsExactly(7, 8);
        assertThat(lines(Map.of("Update.java", code.replace("town", "city").replace("missing", "place"))))
                .isEmpty();
    }

    @Test
    public void followsExplicitAndGeneratedNestedAccessorsButNotAnOverload() {
        String code = """
                @Data class Address { String city; }
                class Account {
                    public Address getHome() { return null; }
                    public Address getHome(int index) { return null; }
                }
                @Getter @Accessors(prefix="m") class Client { Account mAccount; }
                @Data class Dto { String place; }
                @Mapper interface Export {
                    @Mapping(target="place",source="account.home.town")
                    Dto convert(Client client, @Context Object context);
                }
                """;
        assertThat(lines(Map.of("Export.java", code))).containsExactly(9);
        assertThat(lines(Map.of("Export.java", code.replace("town", "city")))).isEmpty();
    }

    @Test
    public void importedExternalModelsAndOtherFrameworksAreNotGuessed() {
        String code = """
                package api;
                import org.mapstruct.Mapper;
                import org.mapstruct.Mapping;
                import other.User;
                class Dto { String label; }
                @Mapper interface Convert {
                    @Mapping(target="label",source="name")
                    Dto convert(User user);
                }
                """;
        String local = "package ours; public class User { public String surname; }";
        assertThat(lines(Map.of("api/Convert.java", code, "ours/User.java", local))).isEmpty();
        String known = code.replace("other.User", "ours.User");
        assertThat(lines(Map.of("api/Convert.java", known, "ours/User.java", local))).containsExactly(7);
        assertThat(lines(Map.of("api/Convert.java", known.replace("org.mapstruct.Mapper", "third.Mapper"),
                "ours/User.java", local))).isEmpty();
        assertThat(lines(Map.of("api/Convert.java", known.replace("org.mapstruct.Mapping", "third.Mapping"),
                "ours/User.java", local))).isEmpty();
    }
}
