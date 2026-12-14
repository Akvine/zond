package accuracy;

import org.springframework.stereotype.Repository;

public final class OrderQueries {
    @Repository
    public static class OrderRepository {
        private int calls;

        public int calls() {
            return calls;
        }

        public int findById(int id) {
            calls++;
            return id;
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
