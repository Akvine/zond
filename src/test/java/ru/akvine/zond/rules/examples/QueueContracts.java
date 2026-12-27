package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class QueueContracts {
    private QueueContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(861, """
                        import java.util.*;
                        class Pending {
                            public void add() {
                                Queue<String> pending = new ArrayDeque<>();
                                String task = null;
                                pending.offer(task);
                            }
                        }
                        """,
                        "String task = null;", "String task = \"job\";"),
                change(862, """
                        import java.util.*;
                        class Work {
                            public String take() {
                                Deque<String> tasks = new ArrayDeque<>();
                                tasks.push("current");
                                tasks.removeFirst();
                                return tasks.getLast();
                            }
                        }
                        """,
                        "tasks.removeFirst();", "tasks.peekFirst();"),
                change(863, """
                        import java.util.Stack;
                        class History {
                            public String last() {
                                Stack<String> revisions = new Stack<>();
                                return revisions.peek();
                            }
                        }
                        """,
                        "return revisions.peek();", "revisions.push(\"init\"); return revisions.peek();"),
                change(864, """
                        import java.util.*;
                        class Tickets {
                            public List<Long> urgent(PriorityQueue<Long> tasks) {
                                return tasks.stream().limit(3).toList();
                            }
                        }
                        """,
                        ".limit(3)", ".sorted().limit(3)"),
                change(865, """
                        import java.util.*;
                        class Ranking {
                            public record Player(int score) {}
                            public void enroll(Player player) {
                                Queue<Player> board = new PriorityQueue<>();
                                board.offer(player);
                            }
                        }
                        """,
                        "new PriorityQueue<>()", "new PriorityQueue<>(Comparator.comparingInt(Player::score))"),
                change(866, """
                        import java.util.Arrays;
                        class Matrix {
                            public int[][] prepare() {
                                int[][] rows = new int[4][];
                                Arrays.fill(rows, new int[4]);
                                rows[0][0] = 1;
                                return rows;
                            }
                        }
                        """,
                        "Arrays.fill(rows, new int[4]);", "Arrays.setAll(rows, i -> new int[4]);"),
                change(867, """
                        import java.util.Queue;
                        class Worker {
                            public void process(Queue<Long> tasks) {
                                int total = tasks.size();
                                for (int i = 0; i < tasks.size(); i++) {
                                    tasks.remove();
                                }
                            }
                        }
                        """,
                        "i < tasks.size()", "i < total"),
                change(868, """
                        import java.util.concurrent.*;
                        class Inbox {
                            public void enqueue() {
                                BlockingQueue<Long> tasks = new ArrayBlockingQueue<>(1);
                                tasks.add(1L);
                                tasks.add(2L);
                            }
                        }
                        """,
                        "ArrayBlockingQueue<>(1)", "ArrayBlockingQueue<>(2)"));
    }
}
