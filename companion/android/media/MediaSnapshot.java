import android.content.Context;
import android.media.session.MediaSessionManager;
import android.os.Looper;
import local.tablet.companion.MediaReader;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;

/** The ADB reader requests another snapshot with a newline. EOF ends the helper. */
public final class MediaSnapshot {
    private static MediaSessionManager manager() throws Exception {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object main = thread.getMethod("systemMain").invoke(null);
        Context system = (Context)thread.getMethod("getSystemContext").invoke(main);
        Context shell = system.createPackageContext("com.android.shell", 0);
        return shell.getSystemService(MediaSessionManager.class);
    }

    public static void main(String[] args) {
        try {
            MediaSessionManager manager = manager();
            BufferedReader requests = new BufferedReader(new InputStreamReader(System.in));
            String previous = "";
            do {
                JSONObject value = MediaReader.read(manager, null);
                String art = value.optString("art");
                if (!art.isEmpty() && art.equals(previous)) {
                    value.remove("art");
                    value.put("sameArt", true);
                }
                previous = art;
                System.out.println("CPYMEDIA " + value);
                if (System.out.checkError()) break;
            } while (requests.readLine() != null);
        } catch (SecurityException denied) {
            System.out.println("CPYMEDIA {\"error\":\"denied\"}");
        } catch (Exception | LinkageError unsupported) {
            System.out.println("CPYMEDIA {\"error\":\"helper\"}");
        }
        System.out.flush();
        System.exit(0);
    }
}
