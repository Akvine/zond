package accuracy;

public final class SessionCase {
    public static final class Session {
        private String token = "ok";

        public String token() {
            String result = token;
            token = null;
            return result;
        }
    }

    private final Session session = new Session();

    public Session session() {
        return session;
    }

    public static int twice(SessionCase holder) {
        if (holder.session().token() != null) {
            return holder.session().token().length();
        }
        return 0;
    }

    public static int once(SessionCase holder) {
        String token = holder.session().token();
        if (token != null) {
            return token.length();
        }
        return 0;
    }

    public static int direct() {
        String token = null;
        return token.length();
    }

    public static void main(String[] args) {
        System.out.printf("once=%d%n", once(new SessionCase()));
        try {
            twice(new SessionCase());
        } catch (NullPointerException failure) {
            System.out.printf("twice=NPE at %d%n", failure.getStackTrace()[0].getLineNumber());
        }
        try {
            direct();
        } catch (NullPointerException failure) {
            System.out.printf("direct=NPE at %d%n", failure.getStackTrace()[0].getLineNumber());
        }
    }
}
