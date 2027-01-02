package audit;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
public final class Writes {
    public void direct(List<String> codes, PreparedStatement ps) throws SQLException {
        for (String code : codes) {
            ps.setString(1, code);
            ps.executeUpdate();
        }
    }
    public void staged(List<String> codes, PreparedStatement ps) throws SQLException {
        for (String code : codes) {
            ps.setString(1, code);
            ps.addBatch();
        }
        ps.executeBatch();
    }
    public void flushEach(List<String> codes, PreparedStatement ps) throws SQLException {
        for (String code : codes) {
            ps.setString(1, code);
            ps.addBatch();
            ps.executeBatch();
        }
    }
    public void updateLarge(List<String> codes, PreparedStatement ps) throws SQLException {
        for (String code : codes) {
            ps.setString(1, code);
            ps.executeLargeUpdate();
        }
    }
    public void flushLargeEach(List<String> codes, PreparedStatement ps) throws SQLException {
        for (String code : codes) {
            ps.setString(1, code);
            ps.addBatch();
            ps.executeLargeBatch();
        }
    }
    public void badCodes(List<String> codes, PreparedStatement ps) throws SQLException {
        for (String code : codes) {
            try {
                Integer.parseInt(code);
            } catch (NumberFormatException ignored) {
                ps.setString(1, code);
                ps.executeUpdate();
            }
        }
    }
    public void firstBadCode(List<String> codes, PreparedStatement ps) throws SQLException {
        for (String code : codes) {
            try {
                Integer.parseInt(code);
            } catch (NumberFormatException ignored) {
                ps.setString(1, code);
                ps.executeUpdate();
                break;
            }
        }
    }
    public void oneOnly(List<String> codes, PreparedStatement ps) throws SQLException {
        for (String code : codes) {
            ps.setString(1, code);
            ps.executeUpdate();
            break;
        }
    }
    public void onlyFirstViaFlag(List<String> codes, PreparedStatement ps) throws SQLException {
        boolean recorded = false;
        for (String code : codes) {
            if (!recorded) {
                ps.setString(1, code);
                ps.executeUpdate();
                recorded = true;
            }
        }
    }
    public void everyOtherViaFlag(List<String> codes, PreparedStatement ps) throws SQLException {
        boolean recorded = false;
        for (String code : codes) {
            if (!recorded) {
                ps.setString(1, code);
                ps.executeUpdate();
            }
            recorded = !recorded;
        }
    }
    public void onlyOneBySize(List<String> codes, PreparedStatement ps) throws SQLException {
        if (codes.size() > 1) {
            return;
        }
        for (String code : codes) {
            ps.setString(1, code);
            ps.executeUpdate();
        }
    }
    public void mapOne(List<String> codes, PreparedStatement ps) {
        codes.stream().map(code -> write(ps, code)).findFirst();
    }
    public void mapAll(List<String> codes, PreparedStatement ps) {
        codes.stream().map(code -> write(ps, code)).toList();
    }
    public void countOnly(List<String> codes, PreparedStatement ps) {
        codes.stream().map(code -> write(ps, code)).count();
    }
    public int write(PreparedStatement ps, String code) {
        try {
            ps.setString(1,code);
            return ps.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
