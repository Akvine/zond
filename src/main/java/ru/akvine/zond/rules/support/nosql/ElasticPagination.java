package ru.akvine.zond.rules.support.nosql;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.NumericTypes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.nosql.ElasticRequests.Query;

/** Инварианты SearchRequest. Размер окна настраивается на индексе, поэтому ему соответствует отдельный уровень доверия. */
public final class ElasticPagination {
    public enum Kind { WINDOW, NEGATIVE, OFFSET, SCROLL, PIT, SORT, SLICE }

    private static final long DEFAULT_WINDOW = 10_000;
    private static final int DEFAULT_SIZE = 10;

    private ElasticPagination() {
    }

    public static void inspect(Review scan, Kind kind) {
        for (Query query : ElasticRequests.queries(scan)) {
            String detail = problem(query, kind);
            if (detail != null) {
                scan.reportAt(query.site(), detail);
            }
        }
    }

    private static String problem(Query query, Kind kind) {
        Integer from = query.number("from", 0).orElse(null);
        Integer size = query.number("size", DEFAULT_SIZE).orElse(null);
        boolean scroll = query.has("scroll");
        boolean pit = query.has("pit");
        boolean negative = from != null && from < 0 || size != null && size < 0;
        if (negative) {
            return kind == Kind.NEGATIVE ? "Elasticsearch принимает только неотрицательные from и size." : null;
        }
        boolean after = query.has("searchAfter") && query.length("searchAfter").orElse(0) > 0;
        boolean offset = from != null && from > 0;
        switch (kind) {
            case WINDOW -> {
                if (size != null && from != null && (long) from + size > DEFAULT_WINDOW
                        && !after && !query.has("suggest") && !(scroll && offset)) {
                    return "Окно from + size равно " + ((long) from + size)
                            + ". Проверьте index.max_result_window (обычно 10000) или используйте search_after.";
                }
            }
            case OFFSET -> {
                if (after && offset && !scroll) {
                    return "При использовании search_after смещение from должно быть равно нулю.";
                }
            }
            case SCROLL -> {
                if (scroll && !pit) {
                    String option = scrollConflict(query, offset, after, size);
                    if (option != null) {
                        return "Параметр " + option + " несовместим с прокруткой scroll.";
                    }
                }
            }
            case PIT -> {
                if (pit) {
                    String option = snapshotConflict(query);
                    if (option != null) {
                        return "При использовании снимка PIT нельзя указывать " + option
                                + ". Задайте параметры доступа к индексу при открытии снимка.";
                    }
                }
            }
            case SORT -> {
                if (after && !scroll && !offset && wrongFieldCount(query, pit)) {
                    return "В search_after нужны значения всех полей сортировки в том же порядке. "
                            + "Учитывайте дополнительное поле _shard_doc для PIT.";
                }
            }
            case SLICE -> {
                if (query.has("slice") && !scroll && !pit) {
                    return "Для slice в поисковом запросе требуется scroll или снимок PIT.";
                }
            }
        }
        return null;
    }

    private static String scrollConflict(Query query, boolean offset, boolean after, Integer size) {
        if (offset) {
            return "from > 0";
        }
        if (after) {
            return "search_after";
        }
        if (size != null && size == 0) {
            return "size = 0";
        }
        if (query.has("collapse")) {
            return "collapse";
        }
        if (query.has("rescore")) {
            return "rescore";
        }
        if (disabledTracking(query)) {
            return "track_total_hits с ограничением подсчёта";
        }
        return query.argument("requestCache").flatMap(ConstantValues::evaluate)
                .filter(Boolean.TRUE::equals).isPresent() ? "request_cache = true" : null;
    }

    private static String snapshotConflict(Query query) {
        if (query.has("scroll")) {
            return "scroll";
        }
        if (query.has("routing")) {
            return "routing";
        }
        if (query.has("preference")) {
            return "preference";
        }
        return hasIndex(query) ? "index" : null;
    }

    private static boolean wrongFieldCount(Query query, boolean pit) {
        Integer sort = query.length("sort").orElse(null);
        Integer cursor = query.length("searchAfter").orElse(null);
        if (sort == null || cursor == null || sort.equals(cursor)) {
            return false;
        }
        return !pit || cursor != sort + 1;
    }

    private static boolean hasIndex(Query query) {
        return query.has("index") && query.length("index").orElse(0) > 0;
    }

    private static boolean disabledTracking(Query query) {
        Expression setting = query.argument("trackTotalHits").orElse(null);
        if (!(setting instanceof LambdaExpr lambda)) {
            return false;
        }
        Expression option = lambda.getExpressionBody().orElse(null);
        if (!(option instanceof MethodCallExpr call) || call.getArguments().size() != 1) {
            return false;
        }
        Object value = ConstantValues.evaluate(call.getArgument(0)).orElse(null);
        return call.getNameAsString().equals("enabled") && Boolean.FALSE.equals(value)
                || call.getNameAsString().equals("count") && NumericTypes.intConstant(call.getArgument(0))
                .filter(count -> count < Integer.MAX_VALUE).isPresent();
    }
}
