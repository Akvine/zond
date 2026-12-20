package accuracy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.springframework.stereotype.Repository;

public final class OrderQueries {
    @Repository
    public static class OrderRepository {
        private int calls;

        public int calls() {
            return calls;
        }

        public int findById(int id) {
            try (Connection db = DriverManager.getConnection("jdbc:h2:mem:");
                 PreparedStatement statement = db.prepareStatement("select cast(? as integer)")) {
                statement.setInt(1, id);
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    calls++;
                    return rows.getInt(1);
                }
            } catch (SQLException failure) {
                throw new IllegalStateException(failure);
            }
        }
    }

    public static int first(OrderRepository repository, int[] ids) {
        for (int id : ids) {
            return repository.findById(id);
        }
        return -1;
    }

    public static int all(OrderRepository repository, int[] ids) {
        int result = 0;
        for (int id : ids) {
            result += repository.findById(id);
        }
        return result;
    }

    public static int singleton(OrderRepository repository, int id) {
        int result = 0;
        for (int current : new int[]{id}) {
            result += repository.findById(current);
        }
        return result;
    }

    public static int limited(OrderRepository repository, int[] ids) {
        return java.util.Arrays.stream(ids).limit(1).map(repository::findById).sum();
    }
}
