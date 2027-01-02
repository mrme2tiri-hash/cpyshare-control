package local.tablet.companion;

import android.app.Activity;
import android.content.*;
import android.net.Uri;
import android.widget.Toast;
import java.io.*;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

final class SettingsBackup {
    private static final int SAVE = 8051, LOAD = 8052, LIMIT = 512 * 1024;
    private static final String FORMAT = "cpyshare-android-1";
    // Only portable values. Never serialize the entire preference store.
    private static final String[] FLAGS = ("clicks autoSync startupSync periodicSync pcmFallback mediaTcp "
            + "captureAdbInfo mediaKeys interrupt pauseStop resume stallRecovery recover awake wifiLatency "
            + "audioTcp adbFallback quality cinema stability").split(" ");

    static void show(Activity a) {
        new AppDialog(a).setTitle("Backup and restore")
                .setMessage("Save your theme, audio settings and sharing devices before uninstalling. Keep the file private. Pair again on a new install.")
                .setPositiveButton("Back up", (d,i) -> pick(a, true))
                .setNeutralButton("Restore", (d,i) -> pick(a, false))
                .setNegativeButton("Cancel", null).show();
    }

    private static void pick(Activity a, boolean save) {
        Intent intent = new Intent(save ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType(save ? "application/json" : "*/*");
        if (save) intent.putExtra(Intent.EXTRA_TITLE, "cpyshare-android.json");
        try { a.startActivityForResult(intent, save ? SAVE : LOAD); }
        catch (ActivityNotFoundException e) { toast(a, "No document picker available."); }
    }

    static JSONObject snapshot(Context a) throws Exception {
        SharedPreferences p = a.getSharedPreferences("direct", 0);
        JSONObject data = new JSONObject().put("format", FORMAT).put("theme", Palette.choice(a))
                .put("simple", DirectAudioActivity.audioFirst(a));
        Map<String,?> all = p.getAll();
        for (String key : FLAGS) data.put(key, all.get(key));
        for (String key : new String[]{"channels","opusChoice","periodicMinutes","captureMode",ShareNetwork.KEY})
            data.put(key, all.get(key));
        SharingDevices.migrate(p);
        all = p.getAll();
        JSONObject devices = new JSONObject();
        for (String ip : SharingDevices.saved(p)) {
            String prefix = SharingDevices.key(ip);
            JSONObject device = new JSONObject();
            for (String key : new String[]{"Name","Wireless","TlsPort","LegacyPort"})
                device.put(key, all.get(prefix + key));
            devices.put(ip, device);
        }
        return data.put("devices", devices);
    }

    private static int number(JSONObject data, String key, int max) throws Exception {
        Object value = data.get(key);
        if (!(value instanceof Integer) || (int)value < 0 || (int)value > max) throw new IOException();
        return (int)value;
    }

    // Stage both edits before changing any preferences.
    static Runnable prepare(Context a, JSONObject data) throws Exception {
        if (!FORMAT.equals(data.get("format"))) throw new IOException();
        SharedPreferences.Editor appearance = a.getSharedPreferences("appearance",0).edit()
                .putInt("theme", number(data,"theme",4)).remove("dynamic")
                .putBoolean("simple", (Boolean)data.get("simple"));
        SharedPreferences p = a.getSharedPreferences("direct",0);
        SharedPreferences.Editor edit = p.edit();
        for (String key : FLAGS) if (data.has(key)) edit.putBoolean(key,(Boolean)data.get(key));
        if (data.has("channels")) edit.putInt("channels",number(data,"channels",3));
        if (data.has("opusChoice")) edit.putInt("opusChoice",number(data,"opusChoice",3));
        if (data.has(ShareNetwork.KEY)) edit.putInt(ShareNetwork.KEY,number(data,ShareNetwork.KEY,2));
        if (data.has("periodicMinutes")) {
            int minutes = number(data,"periodicMinutes",30);
            if (AudioRecovery.Periodic.interval(minutes) != minutes) throw new IOException();
            edit.putInt("periodicMinutes",minutes);
        }
        if (data.has("captureMode"))
            edit.putString("captureMode",CapturePcm.Mode.valueOf(data.getString("captureMode")).name());
        Set<String> saved = SharingDevices.saved(p);
        JSONObject devices = data.getJSONObject("devices");
        for (Iterator<String> it = devices.keys(); it.hasNext();) {
            String ip = it.next();
            if (!ip.matches("[0-9.]{7,15}")) throw new IOException();
            InetAddress address = InetAddress.getByName(ip);
            if (!ip.equals(address.getHostAddress()) || !AudioInvite.allowed(address)) throw new IOException();
            JSONObject d = devices.getJSONObject(ip);
            if (!saved.add(ip)) continue;
            String prefix = SharingDevices.key(ip);
            String name = d.optString("Name","");
            if (name.length() > 256 || name.matches("(?s).*\\p{Cntrl}.*")) throw new IOException();
            edit.putString(prefix+"Name",name);
            if (d.has("Wireless")) edit.putBoolean(prefix+"Wireless",(Boolean)d.get("Wireless"));
            for (String key : new String[]{"TlsPort","LegacyPort"})
                if (d.has(key)) edit.putInt(prefix+key,number(d,key,65535));
        }
        edit.putStringSet("sharingDevices",saved);
        return () -> { edit.apply(); appearance.apply(); };
    }

    private static void toast(Activity a, String text) {
        AppLog.event(a, "Settings backup · " + text);
        Toast.makeText(a,text,Toast.LENGTH_LONG).show();
    }

    static boolean result(Activity a, int request, int code, Intent intent) {
        if (request != SAVE && request != LOAD) return false;
        if (code != Activity.RESULT_OK || intent == null || intent.getData() == null) return true;
        Uri uri = intent.getData();
        new Thread(() -> {
            try {
                if (!"content".equals(uri.getScheme())) throw new IOException();
                if (request == SAVE) {
                    JSONObject data = snapshot(a);
                    prepare(a,data);
                    byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
                    if (bytes.length > LIMIT) throw new IOException();
                    try (OutputStream out = a.getContentResolver().openOutputStream(uri,"wt")) {
                        out.write(bytes);
                    }
                    a.runOnUiThread(() -> toast(a,"Backup saved"));
                } else {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    try (InputStream in = a.getContentResolver().openInputStream(uri)) {
                        byte[] buffer = new byte[8192];
                        for (int n; (n = in.read(buffer)) != -1;) {
                            if (bytes.size()+n > LIMIT) throw new IOException();
                            bytes.write(buffer,0,n);
                        }
                    }
                    JSONObject data = new JSONObject(bytes.toString("UTF-8"));
                    prepare(a,data);
                    a.runOnUiThread(() -> {
                        if (a.isFinishing() || a.isDestroyed()) return;
                        new AppDialog(a).setTitle("Restore settings?")
                                .setMessage("Replace saved preferences and add missing sharing devices from this file? Only restore a backup you trust.")
                                .setNegativeButton("Cancel",null)
                                .setPositiveButton("Restore",(d,i) -> {
                                    if (DirectAudioService.active || SpeakerService.active) {
                                        toast(a,"Stop audio streaming before restoring."); return;
                                    }
                                    try {
                                        prepare(a,data).run();
                                        toast(a,"Restored. Reopen the app to refresh all screens.");
                                        a.recreate();
                                    } catch (Exception e) { toast(a,"Could not restore settings."); }
                                }).show();
                    });
                }
            } catch (Exception e) {
                a.runOnUiThread(() -> toast(a, request == SAVE ? "Could not save backup." : "Choose a valid cpyshare Android backup."));
            }
        }).start();
        return true;
    }
}
