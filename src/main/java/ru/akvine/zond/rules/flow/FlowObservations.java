package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import java.util.Optional;
import java.util.Set;

/** Связанные сведения о размере коллекции и состоянии Optional. */
public final class FlowObservations {
    private FlowObservations() {}

    public static final String IS_EMPTY_CALL = ".isEmpty()";
    public static final String IS_PRESENT_CALL = ".isPresent()";
    public static final String SIZE_CALL = ".size()";

    // Размер коллекции и связанные с ним ответы isEmpty() и isPresent()
    public static void learnSize(String receiver, FlowValue size, Set<String> names, FlowState state) {
        state.learn(receiver + SIZE_CALL, size, names);
        if (size.min() >= 1) {
            state.learn(
                    receiver + IS_EMPTY_CALL, FlowValue.number(0, 0).withReason(size.reason(), size.origin()), names);
        } else if (size.max() == 0) {
            state.learn(
                    receiver + IS_EMPTY_CALL, FlowValue.number(1, 1).withReason(size.reason(), size.origin()), names);
        }
    }

    public static void learnPresence(
            String receiver, boolean present, String reason, Node origin, Set<String> names, FlowState state) {
        state.learn(
                receiver + IS_PRESENT_CALL,
                FlowValue.number(present ? 1 : 0, present ? 1 : 0).withReason(reason, origin),
                names);
        state.learn(
                receiver + IS_EMPTY_CALL,
                FlowValue.number(present ? 0 : 1, present ? 0 : 1).withReason(reason, origin),
                names);
    }
}
