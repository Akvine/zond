package accuracy;

import java.util.ArrayList;
import java.util.List;

/** Реальное выполнение проверок диапазона и анализ исходников дают один и тот же контрольный пример. */
public final class ReadingValidator {
    public boolean range(String value) {
        double reading;
        try {
            reading = Double.parseDouble(value);
        } catch (NumberFormatException exception) {
            return false;
        }
        if (reading < 0 || reading > 100) {
            return false;
        }
        return true;
    }

    public List<String> problems(String value) {
        List<String> errors = new ArrayList<>();
        Float parsed = null;
        try {
            parsed = Float.valueOf(value);
        } catch (NumberFormatException exception) {
            errors.add("syntax");
        }
        if (parsed != null && parsed < 0) {
            errors.add("range");
        }
        return errors;
    }

    public boolean finiteRange(String value) {
        double reading = Double.parseDouble(value);
        if (!Double.isFinite(reading) || reading < 0 || reading > 100) {
            return false;
        }
        return true;
    }

    public boolean positiveCheck(String value) {
        float reading = Float.parseFloat(value);
        return reading >= 0 && reading <= 100;
    }
}
