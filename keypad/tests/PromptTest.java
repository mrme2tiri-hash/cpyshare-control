package local.tablet.keypad;

public final class PromptTest {
    private static void check(String expected, boolean locked, Boolean visible, int attempts) {
        String actual = KeySink.decision(locked, visible, attempts);
        if (!expected.equals(actual)) throw new AssertionError(actual);
    }

    public static void main(String[] args) {
        check("ready", true, KeySink.promptLine("  mBouncerShowing=true"), 0);
        check("swipe", true, null, 0);
        check("blocked", true, KeySink.promptLine("mPrimaryBouncerIsOrWillBeShowing=false"), 1);
        check("blocked", true, false, 2);
        check("ready", true, true, 2);
        check("unknown", true, KeySink.promptLine("unrelated=true"), 1);
        check("unknown", true, null, 2);
        check("unlocked", false, false, 1);
        check("unlocked", false, true, 0);
    }
}
