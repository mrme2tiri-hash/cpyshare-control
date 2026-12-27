package local.tablet.companion;

// Standalone test for the same per-source policy used by DirectAudioService.
public final class PeriodicSyncTest {
    private static boolean step(AudioRecovery.Periodic timer, int minutes, int excess, boolean gap) {
        return timer.sample(minutes, 2000, 96000, 96000, excess, gap);
    }

    private static void waitFor(AudioRecovery.Periodic timer, int minutes, int steps) {
        for (int i = 0; i < steps; i++)
            if (step(timer, minutes, 220, false)) throw new AssertionError("early sync " + i);
    }

    public static void main(String[] args) {
        if (AudioRecovery.Periodic.interval(-1) != 7) throw new AssertionError();
        for (int minutes : AudioRecovery.Periodic.MINUTES) {
            AudioRecovery.Periodic timer = new AudioRecovery.Periodic();
            waitFor(timer, minutes, minutes * 30);
            if (!step(timer, minutes, 120, false)) throw new AssertionError("missed sync");
            waitFor(timer, minutes, minutes * 30 - 1);
            if (step(timer, minutes, 119, false) || step(timer, minutes, 225, false))
                throw new AssertionError("healthy queue");
            waitFor(timer, minutes, minutes * 30);
            if (step(timer, minutes, 260, true) || step(timer, minutes, 260, false)
                    || !step(timer, minutes, 260, false)) throw new AssertionError("gap");
            waitFor(timer, minutes, minutes * 30);
            waitFor(timer, 0, 1000);
            waitFor(timer, minutes, minutes * 30);
            waitFor(timer, minutes == 3 ? 5 : 3, 90);
        }
    }
}
