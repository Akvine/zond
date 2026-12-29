package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.EmbeddedPersonalDataRule;
import ru.akvine.zond.rules.security.ResourceCredentialRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class PrivateSqlPrecisionTest {
    private static final String CODE = """
            @Entity @Table(name = "PARTNERS", schema = "biz")
            class Partner {
                @Convert(converter = SafeText.class)
                @Column(name = "PASSWORD")
                private String password;
            }
            class SafeText implements AttributeConverter<String, String> {
                public String convertToDatabaseColumn(String input) {
                    return input == null ? null : service.encrypt(input);
                }
                public String convertToEntityAttribute(String stored) {
                    return stored != null ? service.decrypt(stored) : null;
                }
            }
            """;
    private static final String OPAQUE = "abcdef1434527ad6".repeat(4);
    private final ResourceCredentialRule rule = new ResourceCredentialRule();

    @TempDir
    public Path folder;

    @Test
    public void protectsOnlyTheMappedColumnAndOnlyWithOpaqueValues() {
        ProjectFixture app = new ProjectFixture(folder)
                .source("Partner.java", CODE)
                .write("create.sql", """
                        INSERT INTO biz.partners (password) VALUES ('%s');
                        INSERT INTO biz.partners (password) VALUES ('fixture!3148');
                        INSERT INTO other.partners (password) VALUES ('%s');
                        INSERT INTO biz.partners (api_secret) VALUES ('%s');
                        INSERT INTO biz.people (password) VALUES ('%s');
                        UPDATE biz.partners SET password = '%s' WHERE id = 1;
                        """.formatted(OPAQUE, OPAQUE, OPAQUE, OPAQUE, OPAQUE));
        assertThat(app.check(rule)).extracting(Violation::line).containsExactly(2, 3, 4, 5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"input", "service.encode(input)", "flag ? input : service.encrypt(input)",
            "service.encrypt(other)"})
    public void unprovenWriteTransformDoesNotHideTheValue(String expression) {
        ProjectFixture app = new ProjectFixture(folder).source("Partner.java", CODE.replace("service.encrypt(input)", expression))
                .write("fixture.sql", "INSERT INTO biz.partners (password) VALUES ('" + OPAQUE + "');");
        assertThat(app.check(rule)).hasSize(1);
    }

    @Test
    public void followsValuesAcrossRowsAndSkipsCommentsBindingsAndExpressions() {
        ProjectFixture app = new ProjectFixture(folder).write("seed.sql", """
                -- INSERT INTO login(password) VALUES('not-a-finding');
                INSERT INTO login (name,password) VALUES ('training, ''first''', NULL), ('B','fixture!54');
                INSERT INTO login ("password",name) VALUES ('fixture!78', concat('x', 'y'));
                INSERT INTO login (id,password) VALUES (10, :pw), (20, hash_value('a','b'));
                INSERT INTO login (name,password) VALUES ('some-text','${REF}');
                UPDATE login SET name='updated', password='fixture!12' WHERE id=2;
                INSERT INTO login (card_number,order_id) VALUES ('4111111111111111','1234567890123456');
                INSERT INTO login (order_id,card_number) VALUES ('4111111111111111', '4111111111111112');
                """);
        assertThat(app.check(rule)).extracting(Violation::line).containsExactly(2, 3, 6);
        assertThat(app.check(new EmbeddedPersonalDataRule())).extracting(Violation::line).containsExactly(7);
    }
}
