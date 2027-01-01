package local.tablet.companion;

import java.io.*;
import java.util.regex.*;

/** Shell output is untrusted. Only numeric readings inside the reported range reach the UI. */
final class RemoteVolume {
    private static final Pattern READING = Pattern.compile("volume is (\\d+) in range \\[(\\d+)\\.\\.(\\d+)\\]");

    interface Shell { int[] run(String command) throws Exception; }

    static int[] read(BufferedReader lines) throws IOException {
        for (int i = 0; i < 32; i++) {
            String line = lines.readLine();
            if (line == null || line.equals("DONE")) break;
            Matcher m = READING.matcher(line);
            if (!m.find()) continue;
            int current = Integer.parseInt(m.group(1)), min = Integer.parseInt(m.group(2)),
                    max = Integer.parseInt(m.group(3));
            if (min <= current && current <= max) return new int[]{current, min, max};
        }
        return null;
    }

    static int[] change(Shell shell, int stream, int value, int before) throws Exception {
        if (stream != 2 && stream != 3 && stream != 4) throw new IllegalArgumentException();
        String volume = "cmd media_session volume --stream " + stream;
        String get = volume + " --get";
        if (value < 0 || value == before) return shell.run(get);
        // Keep setter diagnostics separate from the authoritative readback.
        String verify = " >/dev/null 2>&1; sleep 0.2; " + get;
        int[] actual = shell.run("cmd audio set-volume " + stream + " " + value + verify);
        // Older Android builds lack set-volume. Don't overwrite a rounded or
        // policy-limited value if the device already moved the level.
        if (actual != null && actual[0] == before) {
            actual = shell.run(volume + " --set " + value + verify);
        }
        return actual;
    }
}
