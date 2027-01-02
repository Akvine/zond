package ru.akvine.zond.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.loaders.ScanInputs;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.security.EmbeddedCredentialRule;
import ru.akvine.zond.rules.security.EmbeddedEmailRule;
import ru.akvine.zond.rules.security.EmbeddedPersonalDataRule;
import ru.akvine.zond.rules.security.ResourceCredentialRule;
import ru.akvine.zond.rules.security.SecretInConfigRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class SensitiveResourcePrecisionTest {
    @TempDir
    public Path folder;

    private final EmbeddedEmailRule email = new EmbeddedEmailRule();
    private final List<Rule> rules = List.of(email, new EmbeddedCredentialRule(), new EmbeddedPersonalDataRule(),
            new ResourceCredentialRule(), new SecretInConfigRule());
    private final Scanner scanner = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
            new FileSystemTextFileLoader(), rules, (index, total, rule) -> {}, RuleSettings.empty());

    @Test
    public void legacyPropertiesRetainTheirOwnLineAndNeverExposeTheContents() throws IOException {
        String dummy = "unitX!41f";
        Files.writeString(folder.resolve("partners.properties"), "# café\napi.password=" + dummy,
                java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThat(scan()).singleElement().satisfies(item -> {
            assertThat(item.line()).isEqualTo(2);
            assertThat(item.message()).doesNotContain(dummy);
        });
    }

    @Test
    public void preservesCookieHeaderWhenReadingHttpRequests() throws IOException {
        write("test.http", "Cookie: SESSION=unitX!41f\nCookie: SESSION=; Max-Age=0\nCookie: theme=dark");
        assertThat(scan()).extracting(Violation::line).containsExactly(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            ".env", ".env.production", "configuration.ini", "services.conf", "app.toml",
            "partners.properties", "teams.json", "private.yml", "clients.xml", "schema.sql",
            "orders.csv", "orders.tsv", "local.http", ".npmrc", ".netrc", "entries.ndjson", "events.jsonl",
            "private.tf", "values.tfvars", "run.ps1", "README.md", "contacts.txt", "credentials.local"
    })
    public void additionalInputsSurviveSnapshots(String name) {
        assertThat(ScanInputs.forSnapshot(Path.of("service", name))).isTrue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            .env | export APP_PASSWORD="fixture!651" # local | export APP_PASSWORD=${EXTERNAL}
            .env.prod | API_KEY=fixture!651 | API_KEY=$API_KEY
            .npmrc | //registry.internal/:_authToken=fixture!651 | //registry.internal/:_authToken=${NPM_TOKEN}
            .netrc | machine local login app password fixture!651 | machine local login app password ${EXTERNAL}
            credentials.ini | token=fixture!651 | token-ttl=120
            settings.toml | client_secret = "fixture!651" | client_secret = "REPLACE_ME"
            clients.xml | <client password="fixture!651"/> | <client password="${P}"/>
            settings.xml | <server><password>fixture!651</password></server> | <server><password>${env.PASS}</password></server>
            credentials.xml | <property name="db.password" value="fixture!651"/> | <property name="url" value="application"/>
            settings.json | {"app":{"token":"fixture!651"}} | {"app":{"token":"${P}"}}
            tenants.json | [{"tenant":"a","apiKey":"fixture!651"}] | [{"tenant":"a","apiKey":"${P}"}]
            private.yaml | app: {api-key: fixture!651} | app: {api-key: REPLACE_ME}
            users.properties | account.password=fixture!651 | account.password=ENC(hidden)
            start.sh | java -Dapp.secret=fixture!651 Main | java -Dapp.secret=${SECRET} Main
            """)
    public void detectsEmbeddedSettingsAndDistinguishesExternalSources(String file, String bad, String good)
            throws IOException {
        write(file, bad);
        assertThat(scan()).singleElement().satisfies(issue -> {
            assertThat(issue.ruleCode()).isEqualTo("jr:1281");
            assertThat(issue.reportMessage()).doesNotContain("fixture", "651");
        });
        write(file, good);
        assertThat(scan()).isEmpty();
    }

    @Test
    public void emailAndAdjoiningEscapedCsvValuesHaveTheirOwnColumns() throws IOException {
        write("accounts.csv", """
                name,email,phone,order_id
                "Training, User",first.user+tag@acme.internal,+1 202 555 0148,12025550148
                "Another ""subscriber""\",some.user@example.net,,12025550148
                Demo,notice@org.example,,12025550148
                """);
        assertThat(scan()).extracting(Violation::ruleCode).containsExactlyInAnyOrder("jr:1282", "jr:1283");
        assertThat(scan()).extracting(Violation::line).containsOnly(2);
    }

    @Test
    public void textAndJavaContactsAreNotMistakenForUserInfoOrTestAddresses() throws IOException {
        write("Contacts.java", """
                class Contacts {
                    String recipient = "training.user" + "@acme.internal";
                    String maintenance = "no-reply@corp.internal";
                    String service = "ssh://deploy@node.internal/path";
                    String template = "first@example.org";
                    String invalid = "a..b@host.internal";
                    String url = "https://service:fixture!651@host.internal/";
                    String address = "пользователь+отдел@пример.рф";
                }
                """);
        List<Violation> findings = scan();
        assertThat(findings).extracting(Violation::line).containsExactly(2, 3, 7, 8);
        assertThat(findings.get(1).confidence()).isEqualTo(Confidence.SUSPICION);
        assertThat(findings.get(2).ruleCode()).isEqualTo("jr:1280");
        assertThat(findings).allSatisfy(issue -> assertThat(issue.reportMessage()).doesNotContain(
                "@", "training.user", "fixture", "пользователь", "host.internal", "corp.internal"));
        email.setSettings(RuleSettings.of(Map.of("jr-1282.include-service-addresses", "0")));
        assertThat(scan()).extracting(Violation::line).containsExactly(2, 7, 8);
    }

    @Test
    public void ignoresDisabledKindsAndExcludedInputs() throws IOException {
        write(".env", "APP_PASSWORD=fixture!651");
        write("service.yml", "password: fixture!651");
        write("application-prod.yaml", "password: fixture!651");
        write("src/test/resources/team.json", "{\"email\":\"user@acme.internal\"}");
        write("target/copy.json", "{\"token\":\"fixture!651\"}");
        write("run.sql", "INSERT INTO users (password) VALUES ('fixture!651');");
        write("service.proto", "syntax = \"proto3\";");
        ScanOptions options = ScanOptions.defaults().withSkipTests(true).withSkippedKinds(
                Set.of(FileKind.SENSITIVE_FILES, FileKind.PROTOBUF, FileKind.SQL));
        ScanResult result = scanner.scan(folder, options);
        assertThat(result.filesCount()).isOne();
        assertThat(result.violations()).extracting(Violation::ruleCode).containsExactly("jr:204");
        ScanOptions extraOnly = ScanOptions.defaults().withSkipTests(true)
                .withSkippedKinds(Set.of(FileKind.SQL, FileKind.CONFIG, FileKind.PROTOBUF));
        assertThat(scanner.scan(folder, extraOnly).violations()).extracting(Violation::ruleCode)
                .containsExactly("jr:1281", "jr:1281");
    }

    @Test
    public void selectsPersonalAddressesBeforeApplyingThePerFileLimit() throws IOException {
        write("contacts.csv", "email\n" + "support+queue@unit.internal\n".repeat(90) + "owner.name@unit.internal\n");
        List<Violation> findings = scan();
        assertThat(findings).hasSize(64);
        assertThat(findings).filteredOn(item -> item.confidence() == Confidence.PROBABLE)
                .extracting(Violation::line).containsExactly(92);
        assertThat(findings).filteredOn(item -> item.message().contains("совпадений 27")).hasSize(1);
        email.setSettings(RuleSettings.of(Map.of("jr-1282.include-service-addresses", "0")));
        assertThat(scan()).singleElement().satisfies(item -> {
            assertThat(item.line()).isEqualTo(92);
            assertThat(item.message()).doesNotContain("лимит");
        });
    }

    @Test
    public void followsValuesOnlyIntoCorrespondingPersonalFields() throws IOException {
        write("Data.java", """
                class Data {
                    public void enter() {
                        String raw = "+1 (202) 555-0173";
                        p.setStatus(raw);
                        p.setPhone(raw);
                        map.put("id", raw);
                        map.put("phone", raw);
                        java.util.Map.of("order", raw, "id", "x");
                        java.util.Map.of("order", "ok", "mobile", raw);
                        String code = "sequence: " + raw;
                        String text = "tel:+1 (202) 555-0173";
                        String note = "phoneNumber: +1 (202) 555-0173";
                        String clientPan = "4111111111111111";
                        String reference = "4111111111111111";
                        String patientSSN = "123-45-6789";
                        String hash = "123-45-6789";
                        long contactPhone = 1_202_555_0173L;
                        p.setPhone(1_202_555_0173L);
                        p.setId(1_202_555_0173L);
                    }
                }
                """);
        assertThat(scan()).extracting(Violation::line).containsExactly(3, 11, 12, 13, 15, 17, 18);
    }

    @Test
    public void reportsLiteralAtItsSingleOriginAcrossUsesAndFiles() throws IOException {
        write("Contacts.java", """
                package main;
                public class Contacts {
                    public static final String ONE = "+1 202 555 0173";
                    public static final String TWO = "+1 202 555 0173";
                    public static String CHANGING = "+1 202 555 0173";
                }
                """);
        write("Use.java", """
                package main;
                import static main.Contacts.ONE;
                class Use {
                    public void bind() {
                        String copy = ONE;
                        p.setPhone(copy);
                        p.setPhone(Contacts.ONE);
                        p.setPhone(Contacts.TWO);
                        p.setPhone(Contacts.CHANGING);
                    }
                }
                """);
        List<Violation> findings = scan();
        assertThat(findings).extracting(Violation::line).containsExactly(3, 4);
        assertThat(findings).allSatisfy(issue -> assertThat(issue.file().endsWith("Contacts.java")).isTrue());
    }

    @Test
    public void checksBothBirthDateMeaningAndCalendarValidity() throws IOException {
        write("persons.csv", """
                dateOfBirth,invoiceDate
                2000-02-29,2001-01-01
                1995-02-29,2000-02-29
                31.04.2000,01.05.2000
                29.02.1996,31.12.1999
                3000-01-01,01.01.2000
                """);
        assertThat(scan()).extracting(Violation::line).containsExactly(2, 5);
    }

    @Test
    public void largeExportRetainsLimitedEvidenceAndNeverTheActualAddress() throws IOException {
        write("customers.csv", "email\n" + "recipient@acme.internal\n".repeat(1000));
        List<Violation> findings = scan();
        assertThat(findings).hasSize(64);
        assertThat(findings.getLast().message()).contains("936").doesNotContain("recipient");
    }

    @Test
    public void preservesRelatedFieldsWithoutLinkingUnrelatedRecords() throws IOException {
        write("entries.json", """
                [
                    {"value":"only-fixture-782!","name":"API_KEY"},
                    {"key":"login.password"},
                    {"value":"only-fixture-782!","name":"title"},
                    {"name":"client_secret","value":"${RUNTIME}"},
                    {"name":"DB_PASSWORD","nested":{"value":"only-fixture-782!"}}
                ]
                """);
        write("entries.xml", """
                <items>
                    <item><key>security.client-secret</key><value>only-fixture-782!</value></item>
                    <item><key>security.client-secret</key></item>
                    <item><value>only-fixture-782!</value></item>
                </items>
                """);
        write("entries.yaml", """
                attributes:
                  - name: DB_PASSWORD
                    value: 'only-fixture-782!'
                  - name: API_KEY
                    value: '${EXTERNAL}'
                  - name: title
                    value: 'only-fixture-782!'
                """);
        assertThat(scan()).extracting(finding -> finding.file().getFileName() + ":" + finding.line())
                .containsExactlyInAnyOrder("entries.json:2", "entries.xml:2", "entries.yaml:3");
    }

    @Test
    public void csvQuotedNewlineKeepsPhysicalLocationAndColumn() throws IOException {
        write("imports.csv", """
                id,"comment;with punctuation",phone
                1,"first ""word""
                second",+1 (202) 555-0184
                2,"+1 (202) 555-0183",not-available
                3,"first
                second
                third",+1 (202) 555-0182
                """);
        assertThat(scan()).extracting(Violation::line).containsExactly(3, 7);
    }

    @Test
    public void treatsShellErrorsAndCommandSubstitutionSeparatelyFromFallbacks() throws IOException {
        write(".env.production", """
                DB_PASSWORD=${DB_PASSWORD:?provide it}
                DB_PASSWORD=${DB_PASSWORD:-${ANOTHER}}
                DB_PASSWORD=${DB_PASSWORD:-OnlyFixture94!_}
                DB_PASSWORD=${DB_PASSWORD-OnlyFixture93!_}
                DB_PASSWORD=${DB_PASSWORD?Define the password}
                """);
        write("start.sh", """
                export DB_PASSWORD="$(cat /run/secrets/db)"
                java -jar app.jar --db.password=${DB_PASSWORD:-OnlyFixture94!_}
                export DB_PASSWORD=$RUNTIME
                """);
        assertThat(scan()).extracting(finding -> finding.file().getFileName() + ":" + finding.line())
                .containsExactlyInAnyOrder(".env.production:3", ".env.production:4", "start.sh:2");
    }

    @Test
    public void terraformRequiresLiteralAndCorrectVariableScope() throws IOException {
        write("app.tf", """
                variable "db_password" {
                  sensitive = true
                  default = "OnlyFixture94!_"
                }
                variable "title" { default = "OnlyFixture94!_" }
                resource "sample" "test" {
                  password = var.secret
                  api_key = lookup(local.secrets, "api-key")
                  password = "OnlyFixture94!_"
                }
                """);
        assertThat(scan()).extracting(Violation::line).containsExactly(3, 9);
    }

    @Test
    public void separatesUriPasswordFromDynamicUsernameAndScpAddress() throws IOException {
        write("db.ini", """
                first=jdbc:vendor://${USER}:OnlyFixture94!_@engine.invalid/db
                second=jdbc:vendor://guest:password@engine.invalid/db
                third=jdbc:vendor://guest:${DB_PASSWORD}@engine.invalid/db
                fourth=ssh://git@code.internal/project
                origin=git@code.internal:team/example.git
                """);
        assertThat(scan()).extracting(Violation::line).containsExactly(1, 2);
    }

    @Test
    public void distinguishesDocumentationFromProductionSettings() throws IOException {
        write("README.md", "Contact test.user@unit.internal\nAPI_KEY=OnlyFixture982!\n");
        write("contacts.txt", "Contact team.user@unit.internal\n");
        write("credentials.local", "API_KEY=OnlyFixture983!\n");
        assertThat(scan()).hasSize(4).filteredOn(item -> item.file().endsWith("README.md")).hasSize(2)
                .allSatisfy(item -> assertThat(item.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION));
    }

    public List<Violation> scan() {
        return scanner.scan(folder).violations();
    }

    public void write(String name, String contents) throws IOException {
        Path path = folder.resolve(name);
        Files.createDirectories(path.getParent());
        Files.writeString(path, contents);
    }
}
