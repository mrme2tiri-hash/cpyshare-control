import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.*;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.media.session.MediaSessionManager;
import android.os.Looper;
import android.util.Base64;
import local.tablet.companion.MediaReader;
import org.json.JSONObject;
import java.io.*;

/** Shell app_process has no normal Application. Keep package queries independent of media startup. */
public final class MediaSnapshot extends ContextWrapper {
    private static Context shell;
    private static String phase = "looper";

    private MediaSnapshot(Context base) { super(base); }
    @Override public Context getApplicationContext() { return this; }

    private static MediaSessionManager manager() throws Exception {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        phase = "system context";
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object main = thread.getMethod("systemMain").invoke(null);
        Context system = (Context)thread.getMethod("getSystemContext").invoke(main);
        phase = "shell context";
        shell = new MediaSnapshot(system.createPackageContext("com.android.shell", 0));
        phase = "media manager";
        try {
            MediaSessionManager service = shell.getSystemService(MediaSessionManager.class);
            if (service != null) return service;
        } catch (NullPointerException missingApplication) {
            // Some service factories assume that an application is attached to ActivityThread.
        }
        phase = "media manager with shell context";
        return MediaSessionManager.class.getConstructor(Context.class).newInstance(shell);
    }

    private static JSONObject application(String pkg) {
        JSONObject result = new JSONObject();
        if (shell == null || !pkg.matches("[A-Za-z0-9_.]{1,255}")) return result;
        try {
            PackageManager pm = shell.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            String label = info.loadLabel(pm).toString().trim();
            result.put("label", label.substring(0, Math.min(80, label.length())));
            if (info.icon == 0) return result;
            Drawable icon = info.loadIcon(pm);
            Bitmap image = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
            icon.setBounds(0, 0, 96, 96);
            icon.draw(new Canvas(image));
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (image.compress(Bitmap.CompressFormat.PNG, 100, bytes) && bytes.size() <= 24576)
                result.put("icon", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP));
        } catch (Exception | LinkageError unavailable) { /* Receiver supplies its own badge. */ }
        return result;
    }

    public static void main(String[] args) throws Exception {
        PrintStream output = new PrintStream(new FileOutputStream(FileDescriptor.out), true);
        BufferedReader requests = new BufferedReader(new InputStreamReader(new FileInputStream(FileDescriptor.in)));
        MediaSessionManager service = null;
        String previous = "", lastPackage = "", request = "";
        JSONObject failure = null;
        do {
            JSONObject value;
            if (request.startsWith("icon ")) {
                value = application(request.substring(5));
            } else if (failure != null) {
                value = failure;
            } else try {
                if (service == null) service = manager();
                phase = "session query";
                value = MediaReader.read(service, null, shell);
                String art = value.optString("art");
                if (!art.isEmpty() && art.equals(previous) && lastPackage.equals(value.optString("app"))) {
                    value.remove("art");
                    value.put("sameArt", true);
                }
                previous = art;
                lastPackage = value.optString("app");
            } catch (Exception | LinkageError problem) {
                Throwable cause = problem.getCause() == null ? problem : problem.getCause();
                failure = new JSONObject().put("error", cause instanceof SecurityException ? "denied" : "helper")
                        .put("phase", phase).put("kind", cause.getClass().getSimpleName());
                value = failure;
            }
            output.println("CPYMEDIA " + value);
            if (output.checkError()) break;
        } while ((request = requests.readLine()) != null);
        System.exit(0);
    }
}
