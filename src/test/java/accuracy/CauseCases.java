package accuracy;

import java.io.IOException;

public final class CauseCases {
    public static void read() throws IOException {
        throw new IOException("source");
    }

    public static void direct() {
        try {
            read();
        } catch (IOException ex) {
            throw new IllegalStateException("direct", ex);
        }
    }

    public static void alias() {
        try {
            read();
        } catch (IOException ex) {
            Throwable cause = ex;
            throw new IllegalStateException("alias", cause);
        }
    }

    public static void lost() {
        try {
            read();
        } catch (IOException ex) {
            throw new IllegalStateException("lost");
        }
    }

    public static void throughVariable() {
        try {
            read();
        } catch (IOException ex) {
            IllegalStateException failure = new IllegalStateException("throughVariable");
            throw failure;
        }
    }

    public static void branch(boolean keep) {
        try {
            read();
        } catch (IOException ex) {
            if (keep) {
                IllegalStateException wrapper = new IllegalStateException("branchTrue");
                wrapper.initCause(ex);
                throw wrapper;
            }
            throw new IllegalStateException("branchFalse");
        }
    }
}
