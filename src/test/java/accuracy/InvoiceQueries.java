package accuracy;

import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.BeanPropertySqlParameterSource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.Map;

/** Одни и те же методы выполняются на H2 и анализируются правилами по их исходному коду. */
public final class InvoiceQueries {
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    public InvoiceQueries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    public static final class Filter {
        public int getInvoiceId() {
            return 7;
        }
    }

    public static final class Invoice {
        private int id;
        private String caption;

        public int getId() {
            return id;
        }

        public void setId(int id) {
            this.id = id;
        }

        public String getCaption() {
            return caption;
        }

        public void setCaption(String caption) {
            this.caption = caption;
        }
    }

    public int twoColumns() {
        return jdbc.queryForObject("select id, caption from invoice", Integer.class);
    }

    public int oneColumn() {
        return jdbc.queryForObject("select id from invoice", Integer.class);
    }

    public int wrongLabel() {
        return jdbc.queryForObject("select id as payment from invoice", (rs, row) -> rs.getInt("bill"));
    }

    public int correctLabel() {
        return jdbc.queryForObject("select id as payment from invoice", (rs, row) -> rs.getInt("payment"));
    }

    public int wrongIndex() {
        return jdbc.queryForObject("select id from invoice", (rs, row) -> rs.getInt(2));
    }

    public int correctIndex() {
        return jdbc.queryForObject("select id from invoice", (rs, row) -> rs.getInt(1));
    }

    public int emptyMaximum() {
        return jdbc.queryForObject("select max(id) from invoice where id < 0", Integer.class);
    }

    public int defaultMaximum() {
        return jdbc.queryForObject("select coalesce(max(id), 0) from invoice where id < 0", Integer.class);
    }

    public int missingProperty() {
        return named.queryForObject("select count(*) from invoice where id = :paymentId",
                new BeanPropertySqlParameterSource(new Filter()), Integer.class);
    }

    public int presentProperty() {
        return named.queryForObject("select count(*) from invoice where id = :invoiceId",
                new BeanPropertySqlParameterSource(new Filter()), Integer.class);
    }

    public int missingMapKey() {
        return named.queryForObject("select count(*) from invoice where id = :invoiceId",
                Map.of("paymentId", 7), Integer.class);
    }

    public int presentMapKey() {
        return named.queryForObject("select count(*) from invoice where id = :invoiceId",
                Map.of("invoiceId", 7), Integer.class);
    }

    public Invoice incomplete() {
        return jdbc.queryForObject("select id from invoice", new BeanPropertyRowMapper<>(Invoice.class, true));
    }

    public Invoice complete() {
        return jdbc.queryForObject("select id, caption from invoice", new BeanPropertyRowMapper<>(Invoice.class, true));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public int[] emptyMapBatch() {
        return named.batchUpdate("update invoice set caption = 'May' where id = 7", new Map[0]);
    }

    public int[] emptySourceBatch() {
        return named.batchUpdate("update invoice set caption = 'May' where id = 7", new SqlParameterSource[0]);
    }

    public int[] oneEmptyParameterSet() {
        return named.batchUpdate("update invoice set caption = 'May' where id = 7",
                new SqlParameterSource[] {new MapSqlParameterSource()});
    }

    public Date invalidType() {
        return jdbc.queryForObject("select id from invoice", (rs, row) -> rs.getDate(1));
    }

    public double rounded() {
        return jdbc.queryForObject("select amount from invoice", (rs, row) -> rs.getDouble(1));
    }

    public BigDecimal exact() {
        return jdbc.queryForObject("select amount from invoice", (rs, row) -> rs.getBigDecimal(1));
    }
}
