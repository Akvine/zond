package ru.akvine.zond.rules.support;

/** Какие завершения необходимы до начала обработчика CompletionStage. */
public enum StageTrigger {
    START(0),
    PREVIOUS(0),
    BOTH(1),
    EITHER(1);

    private final int actionIndex;

    private StageTrigger(int actionIndex) {
        this.actionIndex = actionIndex;
    }

    public int actionIndex() {
        return actionIndex;
    }

    public static StageTrigger of(String method) {
        return switch (method) {
            case "thenRun", "thenRunAsync", "thenApply", "thenApplyAsync", "thenAccept", "thenAcceptAsync",
                    "thenCompose", "thenComposeAsync", "whenComplete", "whenCompleteAsync", "handle", "handleAsync"
                    -> PREVIOUS;
            case "thenCombine", "thenCombineAsync", "thenAcceptBoth", "thenAcceptBothAsync",
                    "runAfterBoth", "runAfterBothAsync" -> BOTH;
            case "applyToEither", "applyToEitherAsync", "acceptEither", "acceptEitherAsync",
                    "runAfterEither", "runAfterEitherAsync" -> EITHER;
            default -> START;
        };
    }
}
