import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.*;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.media.session.MediaSessionManager;
import android.os.Looper;
import android.util.Base64;
import local.tablet.companion.MediaReader;
import local.tablet.companion.MediaLink;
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
        // app_process may start outside Zygote's framework initialization.
        // On newer Android versions the session manager constructor dereferences
        // this process-local registry even with a valid shell Context.
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            phase = "media service registry";
            try {
                Class<?> init = Class.forName("android.media.MediaFrameworkPlatformInitializer");
                if (init.getMethod("getMediaServiceManager").invoke(null) == null) {
                    Class<?> type = Class.forName("android.media.MediaServiceManager");
                    init.getMethod("setMediaServiceManager", type).invoke(null, type.getConstructor().newInstance());
                }
            } catch (ReflectiveOperationException | LinkageError unsupported) {
                // Older and vendor builds can still support the ordinary API.
            }
        }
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

    private static MediaSessionManager service;
    private static String previous = "", lastPackage = "";

    private static JSONObject snapshot() throws Exception {
        if (service == null) service = manager();
        phase = "session query";
        JSONObject value = MediaReader.read(service, null, shell);
        String art = value.optString("art");
        if (!art.isEmpty() && art.equals(previous) && lastPackage.equals(value.optString("app"))) {
            value.remove("art");
            value.put("sameArt", true);
        }
        previous = art;
        lastPackage = value.optString("app");
        return value;
    }

    private static JSONObject error(Throwable problem) throws Exception {
        Throwable cause = problem.getCause() == null ? problem : problem.getCause();
        return new JSONObject().put("error", cause instanceof SecurityException ? "denied" : "helper")
                .put("phase", phase).put("kind", cause.getClass().getSimpleName());
    }

    private static String reply(int command) throws Exception {
        try {
            if (command == MediaLink.ICON) return application(lastPackage).toString();
            if (command == MediaLink.SAMPLE) return snapshot().toString();
            phase = "source controls";
            boolean sent = service != null && !lastPackage.isEmpty()
                    && MediaReader.dispatch(service, lastPackage, command);
            return new JSONObject().put("sent", sent).toString();
        } catch (Exception | LinkageError problem) {
            return error(problem).toString();
        }
    }

    public static void main(String[] args) throws Exception {
        PrintStream output = new PrintStream(new FileOutputStream(FileDescriptor.out), true);
        BufferedReader requests = new BufferedReader(new InputStreamReader(new FileInputStream(FileDescriptor.in)));
        if (args.length > 0 && args[0].equals("tcp")) {
            try {
                MediaLink.serve(output, MediaSnapshot::reply, args.length == 2 && args[1].equals("controls"));
            } finally { System.exit(0); }
            return;
        }
        String request = "";
        JSONObject failure = null;
        do {
            JSONObject value;
            if (request.startsWith("icon ")) {
                value = application(request.substring(5));
            } else if (failure != null) {
                value = failure;
            } else try {
                value = snapshot();
            } catch (Exception | LinkageError problem) {
                failure = error(problem);
                value = failure;
            }
            output.println("CPYMEDIA " + value);
            if (output.checkError()) break;
        } while ((request = requests.readLine()) != null);
        System.exit(0);
    }
}
