package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class AlgorithmContracts {
    private AlgorithmContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(855, """
                        import java.util.Arrays;
                        class Group {
                            public boolean contains(int[] data, int key) {
                                return Arrays.binarySearch(data, key) != -1;
                            }
                        }
                        """,
                        "!= -1", ">= 0"),
                change(856, """
                        import java.util.*;
                        class Terms {
                            public String label(List<String> labels, String term) {
                                int position = Collections.binarySearch(labels, term);
                                return labels.get(position);
                            }
                        }
                        """,
                        "return labels.get(position);", "return position < 0 ? \"\" : labels.get(position);"),
                change(857, """
                        import java.util.*;
                        class Slots {
                            public int find(int hour) {
                                List<Integer> schedule = List.of(10, 4, 17);
                                return Collections.binarySearch(schedule, hour);
                            }
                        }
                        """,
                        "10, 4, 17", "4, 10, 17"),
                change(858, """
                        class Plan {
                            public int firstReady(int low, int high, int limit) {
                                while (low < high) {
                                    int mid = (low + high) / 2;
                                    if (mid < limit) { low = mid + 1; } else { high = mid; }
                                }
                                return low;
                            }
                        }
                        """,
                        "(low + high) / 2", "low + (high - low) / 2"),
                change(859, """
                        class Placement {
                            public int firstFit(int[] caps, int requested) {
                                int low = 0;
                                int high = caps.length;
                                while (low < high) {
                                    int middle = low + (high - low) / 2;
                                    if (caps[middle] < requested) { low = middle; } else { high = middle; }
                                }
                                return low;
                            }
                        }
                        """,
                        "low = middle;", "low = middle + 1;"),
                change(860, """
                        class Rates {
                            public int position(long[] rates, long target) {
                                int first = 0;
                                int last = rates.length;
                                while (first <= last) {
                                    int pos = (first + last) >>> 1;
                                    if (rates[pos] == target) { return pos; }
                                    if (rates[pos] < target) { first = pos + 1; } else { last = pos - 1; }
                                }
                                return -1;
                            }
                        }
                        """,
                        "last = rates.length;", "last = rates.length - 1;"));
    }
}
