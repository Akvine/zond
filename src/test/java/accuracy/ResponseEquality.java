package accuracy;

import lombok.Data;
import lombok.ToString;

public final class ResponseEquality {
    public enum Status {
        READY, FAILED
    }

    @Data
    public static class Fixed {
        private final Status status = Status.READY;
    }

    @Data
    public static class FixedAnswer extends Fixed {
        private int count;
    }

    @Data
    public static class Variable {
        private final Status status = Status.READY;
        private String id;
    }

    @Data
    @ToString(callSuper = true)
    public static class VariableAnswer extends Variable {
        private int count;
    }
}
