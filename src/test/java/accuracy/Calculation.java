package accuracy;

public final class Calculation {
    public static int square(int x) {
        return x * x;
    }

    public static int compute(int value) {
        square(value);
        return square(value);
    }
}
