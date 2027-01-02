package audit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
public final class Lookups {
    public record Key(int value) {
        private static long comparisons;
        public static long comparisons() {
            return comparisons;
        }
        public static void reset() {
            comparisons = 0;
        }
        @Override public boolean equals(Object other) {
            comparisons++;
            return other instanceof Key that && that.value == value;
        }
        @Override public int hashCode() {
            return value;
        }
    }
    public long byList(List<Key> rows, List<Key> wanted) {
        int count = 0;
        for (Key key : rows) {
            if (wanted.contains(key)) {
                count++;
            }
        }
        return count;
    }
    public long bySet(List<Key> rows, List<Key> wanted) {
        Set<Key> index = new HashSet<>(wanted);
        int count = 0;
        for (Key key : rows) {
            if (index.contains(key)) {
                count++;
            }
        }
        return count;
    }
    public long byListReference(List<Key> rows, List<Key> wanted) {
        return rows.stream().filter(wanted::contains).count();
    }
    public long bySetReference(List<Key> rows, List<Key> wanted) {
        Set<Key> index = new HashSet<>(wanted);
        return rows.stream().filter(index::contains).count();
    }
    public long byListPredicate(List<Key> rows, List<Key> wanted) {
        Predicate<Key> keep = wanted::contains;
        return rows.stream().filter(keep).count();
    }
    public long bySetPredicate(List<Key> rows, List<Key> wanted) {
        Set<Key> index = new HashSet<>(wanted);
        Predicate<Key> keep = index::contains;
        return rows.stream().filter(keep).count();
    }
    public long byListNegation(List<Key> rows, List<Key> wanted) {
        return rows.stream().filter(Predicate.not(wanted::contains)).count();
    }
    public long bySetNegation(List<Key> rows, List<Key> wanted) {
        Set<Key> index = new HashSet<>(wanted);
        return rows.stream().filter(Predicate.not(index::contains)).count();
    }
    public long byListWrapped(List<Key> rows, List<Key> wanted) {
        Collection<Key> view = Collections.unmodifiableCollection(wanted);
        return rows.stream().filter(view::contains).count();
    }
    public long bySetWrapped(List<Key> rows, List<Key> wanted) {
        Collection<Key> view = Collections.unmodifiableCollection(new HashSet<>(wanted));
        return rows.stream().filter(view::contains).count();
    }
    public long byListPredicateMethod(List<Key> rows, List<Key> wanted) {
        return rows.stream().filter(membership(wanted)).count();
    }
    public long bySetPredicateMethod(List<Key> rows, List<Key> wanted) {
        return rows.stream().filter(membership(new HashSet<>(wanted))).count();
    }
    public Predicate<Key> membership(Collection<Key> wanted) {
        return wanted::contains;
    }
    public long byListConcat(List<Key> rows, List<Key> wanted) {
        return rows.stream().filter(r -> Stream.concat(wanted.stream(), Stream.<Key>empty()).anyMatch(r::equals)).count();
    }
    public long byListBinary(List<Key> rows, List<Key> wanted) {
        List<Key> sorted = new ArrayList<>(wanted);
        sorted.sort(java.util.Comparator.comparingInt(Key::value));
        return rows.stream().filter(r -> Collections.binarySearch(sorted, r, java.util.Comparator.comparingInt(Key::value)) >= 0).count();
    }
    public long byListRemoveIf(List<Key> rows, List<Key> wanted) {
        List<Key> kept = new ArrayList<>(rows);
        kept.removeIf(wanted::contains);
        return kept.size();
    }
    public long bySetRemoveIf(List<Key> rows, List<Key> wanted) {
        List<Key> kept = new ArrayList<>(rows);
        Set<Key> index = new HashSet<>(wanted);
        kept.removeIf(index::contains);
        return kept.size();
    }
    public long byListComposition(List<Key> rows, List<Key> wanted) {
        Predicate<Key> positive = key -> key.value() >= 0;
        return rows.stream().filter(positive.and(wanted::contains)).count();
    }
    public long bySetComposition(List<Key> rows, List<Key> wanted) {
        Predicate<Key> positive = key -> key.value() >= 0;
        Set<Key> index = new HashSet<>(wanted);
        return rows.stream().filter(positive.and(index::contains)).count();
    }
}
