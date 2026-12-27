package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.loaders.ScanInputs;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.AddedRequiredProtoFieldRule;
import ru.akvine.zond.rules.logical.DuplicateProtoMemberRule;
import ru.akvine.zond.rules.logical.IncompatibleProtoFieldRule;
import ru.akvine.zond.rules.logical.InvalidProtoFieldNumberRule;
import ru.akvine.zond.rules.logical.LossyProtoConversionRule;
import ru.akvine.zond.rules.logical.LostProtoPresenceRule;
import ru.akvine.zond.rules.logical.MergedProtoFieldsRule;
import ru.akvine.zond.rules.logical.MissingProtoEnumZeroRule;
import ru.akvine.zond.rules.logical.RenumberedProtoMemberRule;
import ru.akvine.zond.rules.logical.ReservedProtoMemberRule;
import ru.akvine.zond.rules.logical.UnreservedProtoRemovalRule;
import ru.akvine.zond.rules.support.protobuf.ProtoBaseline;
import ru.akvine.zond.rules.support.protobuf.ProtoDocument;
import ru.akvine.zond.rules.support.protobuf.ProtoIndex;
import ru.akvine.zond.rules.support.protobuf.ProtoParser;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class ProtobufPrecisionTest {
    private static final String PATH = "src/main/proto/ledger.proto";
    private static final String HEADER = "syntax = \"proto3\";\npackage demo;\n";

    private ScanContext context(String source) {
        return sample("@@" + PATH + "\n" + source);
    }

    private List<Violation> check(EnterpriseRule rule, String body) {
        return rule.checkContext(context(HEADER + body));
    }

    @ParameterizedTest
    @CsvSource({"0,true", "1,false", "18999,false", "19000,true", "19999,true", "20000,false",
            "536870911,false", "536870912,true", "0x4a38,true", "0x4e20,false", "017,false"})
    public void tagsBelongToTheirOwnDomain(String number, boolean invalid) {
        for (String field : List.of("string name = %s;", "oneof variant { int64 id = %s; }",
                "map<string, bytes> labels = %s;")) {
            String body = "message Card {\n" + field.formatted(number) + "\n}";
            assertThat(check(new InvalidProtoFieldNumberRule(), body)).as(body).hasSize(invalid ? 1 : 0);
        }
        assertThat(check(new InvalidProtoFieldNumberRule(), "enum State { ZERO = 0; OTHER = " + number + "; }")).isEmpty();
    }

    @Test
    public void optionsCommentsAndNestedTypesDoNotLeakNamesOrNumbers() {
        String body = """
                /* message Fake { int64 ignored = 0; }
                   reserved 3; */
                message Outer {
                    message Inner { reserved 1; bytes id = 2; }
                    option (custom) = { field: "reserved 1; }" };
                    string id = 1 [(metadata).name = "/* label */; //"];
                    oneof content {
                        string text = 2;
                        bytes blob = 3;
                    }
                    // repeated int64 ignored = 19000;
                    map<string, Inner> values = 4;
                }
                """;
        assertThat(check(new DuplicateProtoMemberRule(), body)).isEmpty();
        assertThat(check(new InvalidProtoFieldNumberRule(), body)).isEmpty();
        assertThat(check(new ReservedProtoMemberRule(), body)).isEmpty();
        assertThat(check(new DuplicateProtoMemberRule(), body.replace("blob = 3", "blob = 1")))
                .singleElement().satisfies(issue -> assertThat(issue.line()).isEqualTo(11));
        assertThat(check(new DuplicateProtoMemberRule(), body.replace("blob = 3", "text = 3"))).hasSize(1);
        assertThat(check(new DuplicateProtoMemberRule(), body.replace("values = 4", "values = 3"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "7", "11", "300", "536870911"})
    public void rangesAreInclusiveAndMayBeDeclaredAfterFields(String number) {
        String body = "message Job { string id = " + number + "; reserved 300 to max, 2 to 7, 11; }";
        assertThat(check(new ReservedProtoMemberRule(), body)).hasSize(1);
        assertThat(check(new ReservedProtoMemberRule(), body.replace("reserved 300 to max, 2 to 7, 11", "reserved 1, 8 to 10"))).isEmpty();
        assertThat(check(new ReservedProtoMemberRule(), body.replace("300 to max, 2 to 7, 11", "'old', 'id'"))).hasSize(1);
    }

    @Test
    public void enumAliasesRequireExplicitPermissionAndFirstZeroBelongsToProto3() {
        String aliases = "enum Entry { option allow_alias = true; EMPTY = 0; ON = 1; OPEN = 1; }";
        assertThat(check(new DuplicateProtoMemberRule(), aliases)).isEmpty();
        assertThat(check(new DuplicateProtoMemberRule(), aliases.replace("true", "false"))).hasSize(1);
        assertThat(check(new DuplicateProtoMemberRule(), aliases.replace("OPEN", "ON"))).hasSize(1);
        assertThat(check(new ReservedProtoMemberRule(), "enum Code { ZERO = 0; BAD = -2; reserved -5 to -1; }")).hasSize(1);
        String changed = "enum Code { ACTIVE = 1; EMPTY = 0; }";
        assertThat(check(new MissingProtoEnumZeroRule(), changed)).hasSize(1);
        assertThat(new MissingProtoEnumZeroRule().checkContext(context("syntax='proto2';" + changed))).isEmpty();
    }

    private ScanContext change(String before, String after) {
        ScanContext context = context(after);
        TextFile file = new TextFile(Path.of(PATH), before.lines().toList(), TextFileType.PROTOBUF);
        ProtoBaseline.attach(context, () -> Map.of(file.path(), ProtoParser.parse(file)));
        return context;
    }

    @ParameterizedTest
    @CsvSource({"int64,string,true", "fixed64,string,true", "bool,float,true", "sint32,int32,true",
            "bytes,string,false", "int32,int64,false", "uint32,uint64,false", "sint32,sint64,false",
            "User,Account,false", "repeated int32,int32,true", "optional string,string,false"})
    public void restrictsWireCompatibilityWarningsToKnownChanges(String oldType, String newType, boolean bad) {
        String body = HEADER + "message Profile { %s key = 1; }";
        ScanContext context = change(body.formatted(oldType), body.formatted(newType));
        assertThat(new IncompatibleProtoFieldRule().checkContext(context)).hasSize(bad ? 1 : 0);
        assertThat(new RenumberedProtoMemberRule().checkContext(context)).isEmpty();
    }

    @Test
    public void protectsRetiredNamesAndNumbersAndComparesOnlyMatchingTypes() {
        String before = HEADER + "message Outer { message Key { int32 id = 4; } }";
        String after = HEADER + "message Outer { message Key { %s } }";
        UnreservedProtoRemovalRule removed = new UnreservedProtoRemovalRule();
        assertThat(removed.checkContext(change(before, after.formatted("")))).hasSize(1);
        assertThat(removed.checkContext(change(before, after.formatted("reserved 4;")))).hasSize(1);
        assertThat(removed.checkContext(change(before, after.formatted("reserved 1 to 5; reserved 'id';")))).isEmpty();
        assertThat(removed.checkContext(change(before, after.formatted("string number = 4;")))).isEmpty();
        assertThat(removed.checkContext(change(before, after.formatted("int32 id = 5;")))).isEmpty();
        assertThat(removed.checkContext(change(before, after.formatted("").replace("Outer", "Another")))).isEmpty();
        assertThat(removed.checkContext(change(before, after.formatted("").replace("package demo", "package beta")))).isEmpty();
        assertThat(removed.checkContext(change(before, after.formatted("/*")))).isEmpty();
        assertThat(removed.checkContext(context(after.formatted("")))).isEmpty();
        assertThat(new RenumberedProtoMemberRule().checkContext(change(before, after.formatted("int32 id = 5;")))).hasSize(1);
    }

    @Test
    public void snapshotIsReadOnlyOnceAndOnlyWhenNeeded() {
        ScanContext context = context(HEADER + "enum Mode { EMPTY = 0; OWNED = 4; }");
        AtomicInteger reads = new AtomicInteger();
        ProtoBaseline.attach(context, () -> {
            reads.incrementAndGet();
            String old = HEADER + "enum Mode { EMPTY = 0; OWNED = 1; }";
            TextFile file = new TextFile(Path.of(PATH), old.lines().toList(), TextFileType.PROTOBUF);
            return Map.of(file.path(), ProtoParser.parse(file));
        });
        assertThat(new DuplicateProtoMemberRule().checkContext(context)).isEmpty();
        assertThat(reads).hasValue(0);
        assertThat(new UnreservedProtoRemovalRule().checkContext(context)).isEmpty();
        assertThat(new RenumberedProtoMemberRule().checkContext(context)).hasSize(1);
        assertThat(reads).hasValue(1);
    }

    @Test
    public void tracksStreamingContractsSeparatelyAndIncludesProtoFilesInSnapshots() {
        assertThat(ScanInputs.forSnapshot(Path.of(PATH))).isTrue();
        assertThat(ScanInputs.forSnapshot(Path.of("ledger.proto.bak"))).isFalse();
        String declarations = """
                option java_package = 'team.client';
                service Accounts {
                    rpc Load(Query) returns (Account);
                    rpc Stream(stream Query) returns (stream Account) {
                        option (custom) = { name: "ignore" };
                    }
                }
                """;
        List<ProtoDocument> contracts = ProtoIndex.files(context(HEADER + declarations));
        assertThat(contracts).singleElement().satisfies(document -> {
            assertThat(document.javaPackage()).isEqualTo("team.client");
            assertThat(document.methods()).hasSize(2);
            assertThat(document.methods().getFirst().streamInput()).isFalse();
            assertThat(document.methods().getFirst().streamOutput()).isFalse();
            assertThat(document.methods().getLast().streamInput()).isTrue();
            assertThat(document.methods().getLast().streamOutput()).isTrue();
        });
        assertThat(ProtoIndex.files(context(HEADER + "message Nest { ".repeat(120) + "}".repeat(120)))).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "int32|int64|false", "uint32|int64|false", "bool|uint64|false", "int32|bool|true",
            "uint32|int32|true", "int64|int32|true", "int64|uint64|true", "uint64|int64|true",
            "sint64|sint32|true", "fixed64|sfixed64|true", "sfixed32|fixed32|true",
            "string|bytes|false", "bytes|string|true", "sint32|sint64|false",
            "map<string, int64>|map<string, int32>|true", "map<int32, User>|map<uint32, User>|true",
            "map<string, bytes>|map<string, string>|true", "map<string, int32>|map<string, int64>|false",
            "map<string, User>|map<string, Account>|false"
    })
    public void checksTheDomainOfOldValuesInTheDirectionOfTheNewReader(String oldType, String newType, boolean risk) {
        String body = HEADER + "message Item { %s key = 1; }";
        ScanContext context = change(body.formatted(oldType), body.formatted(newType));
        assertThat(new LossyProtoConversionRule().checkContext(context)).hasSize(risk ? 1 : 0);
        assertThat(new IncompatibleProtoFieldRule().checkContext(context)).isEmpty();
    }

    @Test
    public void mapEncodingChangesAreDifferentFromNumericTruncation() {
        ScanContext context = change(HEADER + "message Item { map<string, uint32> index = 1; }",
                HEADER + "message Item { map<int32, uint64> index = 1; }");
        assertThat(new LossyProtoConversionRule().checkContext(context)).isEmpty();
        assertThat(new IncompatibleProtoFieldRule().checkContext(context)).hasSize(1);
    }

    @Test
    public void oldAlternativesCanBeRenamedButCombiningIndependentGroupsCanLoseData() {
        String body = HEADER + "message Item { %s }";
        String separate = "oneof a { int32 x = 1; int32 y = 2; } oneof b { int32 z = 3; } string v = 4;";
        String combined = "oneof target { int32 x = 1; int32 y = 2; int32 z = 3; string v = 4; }";
        MergedProtoFieldsRule rule = new MergedProtoFieldsRule();
        ScanContext merged = change(body.formatted(separate), body.formatted(combined));
        assertThat(rule.checkContext(merged)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("x", "z", "target"));
        assertThat(rule.checkContext(change(body.formatted(separate),
                body.formatted(separate.replace("oneof a", "oneof renamed"))))).isEmpty();
        assertThat(rule.checkContext(change(body.formatted(combined), body.formatted(separate)))).isEmpty();
        assertThat(rule.checkContext(change(body.formatted("int32 x = 1;"), body.formatted(combined)))).isEmpty();
    }

    @Test
    public void distinguishesNewRequiredFieldsFromAnOptionalFieldBecomingRequired() {
        String body = "syntax = 'proto2'; message Record { %s }";
        String old = body.formatted("optional string name = 1;");
        ScanContext changed = change(old, body.formatted("required string name = 1; required int32 index = 2;"));
        assertThat(new AddedRequiredProtoFieldRule().checkContext(changed)).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("index"));
        assertThat(new IncompatibleProtoFieldRule().checkContext(changed)).hasSize(1);
        assertThat(new AddedRequiredProtoFieldRule().checkContext(change(old, old
                + "message Other { required int32 k = 3; }"))).isEmpty();
    }

    @Test
    public void implicitScalarPresenceLosesExplicitDefaultsButNotANestedMessage() {
        String body = HEADER + "message Key {} message Record { %s }";
        ScanContext context = change(body.formatted(
                        "optional bool flag = 1; oneof data { int32 code = 2; } optional Key ref = 3;"),
                body.formatted("bool flag = 1; int32 code = 2; Key ref = 3;"));
        assertThat(new LostProtoPresenceRule().checkContext(context)).hasSize(2);
        assertThat(new LostProtoPresenceRule().checkContext(change(body.formatted("optional bool flag = 1;"),
                body.formatted("oneof option { bool flag = 1; }")))).isEmpty();
    }
}
