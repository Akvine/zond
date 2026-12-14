package accuracy;

import java.util.Arrays;
import java.util.stream.IntStream;
import org.springframework.stereotype.Repository;

public final class NextCases {
    @Repository
    public static final class OrderRepository {
        private int reads;
        private int writes;

        public int findById(int id) {
            reads++;
            return id;
        }

        public void save(int id) {
            writes++;
        }

        public String counts() {
            return "reads=" + reads + " writes=" + writes;
        }
    }

    public static void unusedStream(OrderRepository repository, int[] ids) {
        try (IntStream stream = Arrays.stream(ids).map(repository::findById)) {
            System.out.println("parallel=" + stream.isParallel());
        }
    }

    public static void twoCalls(OrderRepository repository, int[] ids) {
        for (int id : ids) {
            int value = repository.findById(id); repository.save(value);
        }
    }

    public static void twoLines(OrderRepository repository, int[] ids) {
        for (int id : ids) {
            int value = repository.findById(id);
            repository.save(value);
        }
    }

    public static void handledThrow(OrderRepository repository, int[] ids) {
        for (int id : ids) {
            try {
                repository.findById(id);
                throw new IllegalStateException("caught inside the loop");
            } catch (IllegalStateException ex) {
                continue;
            }
        }
    }

    public static void noNestedCause() {
        try {
            throw new IllegalStateException("original");
        } catch (IllegalStateException ex) {
            throw new RuntimeException("translated", ex.getCause());
        }
    }

    public static void preservedCause() {
        try {
            throw new IllegalStateException("original");
        } catch (IllegalStateException ex) {
            throw new RuntimeException("translated", ex);
        }
    }
}
