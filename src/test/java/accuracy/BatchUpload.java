package accuracy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** Одна и та же реализация используется для запуска импорта и для статического анализа. */
public final class BatchUpload {
    @Getter
    @RequiredArgsConstructor
    public static final class Upload {
        private final List<?> rows;
    }

    @Getter
    @RequiredArgsConstructor
    public static final class Reading {
        private final String mass;
        private final String quantity;
    }

    public record RowError(Map<String, String> fields) {
    }

    public boolean submit(Upload upload) {
        List<RowError> problems = inspect(upload);
        if (!problems.isEmpty()) {
            return false;
        }
        store(upload);
        return true;
    }

    private List<RowError> inspect(Upload upload) {
        List<RowError> errors = new ArrayList<>();
        List<?> rows = upload.getRows();
        rows.forEach(row -> {
            if (row instanceof Reading) {
                RowError issue = validate((Reading) row);
                if (issue != null) {
                    errors.add(issue);
                }
            } else {
                throw new IllegalArgumentException();
            }
        });
        return errors;
    }

    private RowError validate(Reading input) {
        Map<String, String> fields = new LinkedHashMap<>();
        try {
            Double.parseDouble(input.getMass());
        } catch (NumberFormatException failure) {
            fields.put("mass", "invalid");
        }
        if (fields.isEmpty()) {
            return null;
        } else {
            return new RowError(fields);
        }
    }

    private void store(Upload upload) {
        List<?> rows = upload.getRows();
        rows.forEach(item -> {
            Reading reading = (Reading) item;
            Double.parseDouble(reading.getMass());
            Integer.parseInt(reading.getQuantity());
        });
    }
}
