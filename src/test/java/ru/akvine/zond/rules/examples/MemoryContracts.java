package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class MemoryContracts {
    private MemoryContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(848, """
                        import java.util.*;
                        import java.lang.ref.WeakReference;
                        class Registry {
                            private final Map<Object, Object> metadata = new WeakHashMap<>();
                            public void add(Object key) {
                                metadata.computeIfAbsent(key, id -> List.of(id));
                            }
                        }
                        """,
                        "List.of(id)", "List.of(new WeakReference<>(id))"),
                change(849, """
                        import java.lang.ref.Cleaner;
                        class Session {
                            private static final Cleaner CLEANER = Cleaner.create();
                            private final Runnable cleanup;
                            public Session(Runnable cleanup) {
                                this.cleanup = cleanup;
                                CLEANER.register(this, this::close);
                            }
                            public void close() { cleanup.run(); }
                        }
                        """,
                        "this::close", "cleanup"),
                change(850, """
                        import java.beans.*;
                        class View {
                            private final PropertyChangeSupport events = new PropertyChangeSupport(this);
                            private final PropertyChangeListener subscription = this::refresh;
                            public void start() { events.addPropertyChangeListener("topic", subscription); }
                            public void close() { events.removePropertyChangeListener("topic", this::refresh); }
                            private void refresh(PropertyChangeEvent event) { System.out.println(event.getNewValue()); }
                        }
                        """,
                        "removePropertyChangeListener(\"topic\", this::refresh)",
                        "removePropertyChangeListener(\"topic\", subscription)"),
                change(851, """
                        import java.beans.*;
                        class View {
                            private static final PropertyChangeSupport EVENTS = new PropertyChangeSupport(View.class);
                            private final PropertyChangeListener watch = this::refresh;
                            public void start() { EVENTS.addPropertyChangeListener(watch); }
                            public void close() { }
                            private void refresh(PropertyChangeEvent event) { System.out.println(event.getNewValue()); }
                        }
                        """,
                        "close() { }", "close() { EVENTS.removePropertyChangeListener(watch); }"),
                change(852, """
                        import java.util.*;
                        import java.util.concurrent.*;
                        class Audit {
                            private static final Queue<String> pending = new ConcurrentLinkedQueue<>();
                            public boolean record(String request) { return pending.offer(request); }
                        }
                        """,
                        "new ConcurrentLinkedQueue<>()", "new LinkedBlockingQueue<>(128)"),
                change(853, """
                        import java.lang.ref.WeakReference;
                        class Caption {
                            public String label(WeakReference<String> cache) {
                                return cache.get() != null ? cache.get().trim() : "";
                            }
                        }
                        """,
                        "return cache.get() != null ? cache.get().trim() : \"\";",
                        """
                        String text = cache.get();
                                return text != null ? text.trim() : "";
                        """),
                change(854, """
                        class Task {
                            public void execute(ClassLoader plugin, Runnable task) {
                                Thread worker = Thread.currentThread();
                                ClassLoader saved = worker.getContextClassLoader();
                                worker.setContextClassLoader(plugin);
                                task.run();
                                worker.setContextClassLoader(saved);
                            }
                        }
                        """,
                        """
                        task.run();
                                worker.setContextClassLoader(saved);
                        """,
                        """
                        try {
                                    task.run();
                                } finally {
                                    worker.setContextClassLoader(saved);
                                }
                        """));
    }
}
