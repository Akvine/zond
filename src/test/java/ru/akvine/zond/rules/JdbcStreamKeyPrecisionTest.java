package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.streams.ToMapWithoutMergeRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class JdbcStreamKeyPrecisionTest {
    private static final String SCHEMA = "create table items (item_id bigint, title varchar(50), primary key (item_id));";
    private static final String FIND = """
            class Base<T> {
                private final JdbcTemplate db;
                private final String table;
                private final RowMapper<T> mapper;
                private final String[] fields;

                public Base(JdbcTemplate db, String table, RowMapper<T> mapper, String[] fields) {
                    this.db = db;
                    this.table = table;
                    this.mapper = mapper;
                    this.fields = fields;
                }

                public List<T> selected(Set<Long> ids) {
                    if (ids.isEmpty()) {
                        return List.of();
                    }
                    String sql = rows().where("item_id in (:ids)").orderBy("item_id").build();
                    return db.query(sql, Map.of("ids", ids), mapper);
                }

                private Select rows() { return Query.select(fields).from(table); }
            }
            """;
    private static final String ROW_MAPPER = """
            class Mapper implements RowMapper<Item> {
                public static final Mapper INSTANCE = new Mapper();
                public Item mapRow(ResultSet cursor, int row) {
                    return new Item().setId(cursor.getLong("item_id")).setTitle(cursor.getString("title"));
                }
            }
            """;

    @Test
    public void inheritsAQueryWithTheCorrectTableAndProjection() {
        assertThat(check(FIND, SCHEMA, ROW_MAPPER)).isEmpty();
    }

    @Test
    public void doesNotAssumeUniquenessFromTheGetterName() {
        assertThat(check(FIND, SCHEMA.replace(", primary key (item_id)", ""), ROW_MAPPER)).hasSize(1);
        assertThat(check(FIND, SCHEMA, ROW_MAPPER.replace("getLong", "getInt"))).hasSize(1);
        assertThat(check(FIND, SCHEMA, ROW_MAPPER.replace("item_id", "title"))).hasSize(1);
        assertThat(check(FIND, SCHEMA, ROW_MAPPER.replace("cursor.getLong(\"item_id\")", "42L"))).hasSize(1);
        assertThat(check(FIND.replace("rows().where", "rows().join(tags).where"), SCHEMA, ROW_MAPPER)).hasSize(1);
        assertThat(check(FIND.replace(".from(table)", ".from(table).join(tags)"), SCHEMA, ROW_MAPPER)).hasSize(1);
    }

    private List<Violation> check(String repository, String schema, String mapper) {
        Map<String, String> files = Map.of(
                "Item.java", "@Data @Accessors(chain = true) class Item { Long id; String title; }",
                "Mapper.java", mapper,
                "Store.java", """
                        class Store extends Base<Item> {
                            private static final String[] FIELDS = {"item_id", "title"};
                            public Store(JdbcTemplate db) { super(db, "items", Mapper.INSTANCE, FIELDS); }
                        }
                        """,
                "Base.java", repository,
                "Lookup.java", """
                        class Lookup {
                            private Store store;
                            public void index(Set<Long> ids) {
                                store.selected(ids).stream().collect(Collectors.toMap(Item::getId, x -> x));
                            }
                        }
                        """);
        TextFile migration = new TextFile(Path.of("db/migration/V1__schema.sql"), List.of(schema), TextFileType.SQL);
        ScanContext context = new ScanContext(Path.of("."), RuleTests.project(files), List.of(), List.of(migration));
        return new ToMapWithoutMergeRule().checkContext(context);
    }
}
