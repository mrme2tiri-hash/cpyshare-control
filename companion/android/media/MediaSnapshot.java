import android.content.Context;
import android.media.session.MediaSessionManager;
import android.os.Looper;
import local.tablet.companion.MediaReader;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;

/** The ADB reader requests another snapshot with a newline. EOF ends the helper. */
public final class MediaSnapshot {
    private static Context shell;
    private static String phase = "looper";
    private static MediaSessionManager manager() throws Exception {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        phase = "system context";
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object main = thread.getMethod("systemMain").invoke(null);
        Context system = (Context)thread.getMethod("getSystemContext").invoke(main);
        phase = "shell context";
        shell = system.createPackageContext("com.android.shell", 0);
        phase = "media manager";
        return shell.getSystemService(MediaSessionManager.class);
    }

    public static void main(String[] args) {
        java.io.PrintStream output = new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true);
        try {
            MediaSessionManager manager = manager();
            BufferedReader requests = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(java.io.FileDescriptor.in)));
            String previous = "";
            do {
                phase = "session query";
                JSONObject value = MediaReader.read(manager, null, shell);
                String art = value.optString("art");
                if (!art.isEmpty() && art.equals(previous)) {
                    value.remove("art");
                    value.put("sameArt", true);
                }
                previous = art;
                output.println("CPYMEDIA " + value);
                if (output.checkError()) break;
            } while (requests.readLine() != null);
        } catch (SecurityException denied) {
            output.println("CPYMEDIA {\"error\":\"denied\"}");
        } catch (Exception | LinkageError unsupported) {
            output.println("CPYMEDIA {" + JSONObject.quote("error") + ":" + JSONObject.quote("helper")
                    + "," + JSONObject.quote("phase") + ":" + JSONObject.quote(phase)
                    + "," + JSONObject.quote("kind") + ":" + JSONObject.quote(unsupported.getClass().getSimpleName()) + "}");
        }
        output.flush();
        System.exit(0);
    }
}
