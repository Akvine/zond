package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.IndexFilter;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class IndexSnapshotPrecisionTest {
    private static final String SCHEMA = """
            CREATE TABLE ledger (entry_id bigint, branch_id bigint, archived boolean);
            CREATE INDEX live_entries ON ledger (branch_id, entry_id) WHERE archived = false;
            """;

    public static DbSchema.Table migrate(String commands) {
        TextFile migration = new TextFile(Path.of("db/migration/postgresql/V1__ledger.sql"),
                (SCHEMA + commands).lines().toList(), TextFileType.SQL);
        return DbSchema.of(List.of(migration)).find("ledger").orElseThrow();
    }

    public static boolean covered(DbSchema.Table table, String key, String flag) {
        return table.hasIndexOn(List.of(key), Set.of(new IndexFilter.Fact(flag, "false")));
    }

    @Test
    public void protectsSharedColumnListsFromTheCallerAndFromLaterRenames() {
        List<String> input = new ArrayList<>(List.of("branchid", "entryid"));
        IndexFilter original = new IndexFilter(true, List.of(new IndexFilter.Fact("archived", "false")));
        DbSchema.Key first = new DbSchema.Key("live_entries", input, false, false, false, original);
        input.clear();
        assertThat(first.columns()).containsExactly("branchid", "entryid");
        assertThatThrownBy(() -> first.columns().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(first.rename("unrelated", "new_name")).isSameAs(first);
        DbSchema.Key changed = first.rename("branch_id", "owner_id").rename("archived", "hidden");
        assertThat(changed.columns()).containsExactly("ownerid", "entryid");
        assertThat(changed.filter().required()).containsExactly(new IndexFilter.Fact("hidden", "false"));
        assertThat(first.columns()).containsExactly("branchid", "entryid");
        assertThat(first.filter().required()).containsExactly(new IndexFilter.Fact("archived", "false"));
    }

    @Test
    public void rollbackRestoresColumnsAndThePartialPredicate() {
        DbSchema.Table table = migrate("""
                BEGIN;
                ALTER TABLE ledger RENAME COLUMN branch_id TO team_id;
                ALTER TABLE ledger RENAME COLUMN archived TO frozen;
                ROLLBACK;
                """);
        assertThat(covered(table, "branch_id", "archived")).isTrue();
        assertThat(covered(table, "branch_id", "frozen")).isFalse();
        assertThat(covered(table, "team_id", "archived")).isFalse();
        assertThat(covered(table, "team_id", "frozen")).isFalse();
    }

    @Test
    public void rollbackToSavepointKeepsOnlyTheEarlierRename() {
        DbSchema.Table table = migrate("""
                BEGIN;
                ALTER TABLE ledger RENAME COLUMN branch_id TO team_id;
                SAVEPOINT after_key;
                ALTER TABLE ledger RENAME COLUMN archived TO frozen;
                ROLLBACK TO SAVEPOINT after_key;
                COMMIT;
                """);
        assertThat(covered(table, "team_id", "archived")).isTrue();
        assertThat(covered(table, "branch_id", "archived")).isFalse();
        assertThat(covered(table, "team_id", "frozen")).isFalse();
    }

    @Test
    public void commitReplacesTheFilterEvenWhenTheKeyHasNotChanged() {
        DbSchema.Table table = migrate("""
                BEGIN;
                ALTER TABLE ledger RENAME COLUMN archived TO hidden;
                COMMIT;
                """);
        assertThat(covered(table, "branch_id", "hidden")).isTrue();
        assertThat(covered(table, "branch_id", "archived")).isFalse();
        assertThat(covered(table, "entry_id", "hidden")).isFalse();
    }
}
