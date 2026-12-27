package local.tablet.companion;

import android.graphics.*;
import android.util.LruCache;
import java.util.Locale;

/** Offline fallback for reports that contain only a package name. */
final class PlayerBadge {
    private static final LruCache<String,Bitmap> cache = new LruCache<>(24);

    static String name(String pkg) {
        switch (pkg) {
            case "com.spotify.music": case "com.spotify.tv.android": case "com.spotify.lite": return "Spotify";
            case "com.google.android.apps.youtube.music": case "com.google.android.youtube.tvmusic": return "YouTube Music";
            case "com.google.android.youtube": case "com.google.android.youtube.tv":
            case "com.amazon.firetv.youtube": return "YouTube";
            case "com.netflix.mediaclient": case "com.netflix.ninja": return "Netflix";
            case "com.amazon.avod.thirdpartyclient": case "com.amazon.amazonvideo.livingroom":
            case "com.amazon.avod": case "com.amazon.avod.standalone": return "Prime Video";
            case "com.crunchyroll.crunchyroid": case "com.crunchyroll.android.tv": return "Crunchyroll";
            case "com.android.chrome": case "com.chrome.beta": return "Chrome";
            case "org.mozilla.firefox": case "org.mozilla.firefox_beta": return "Firefox";
            case "com.brave.browser": return "Brave";
            case "com.microsoft.emmx": return "Edge";
            case "com.sec.android.app.sbrowser": return "Samsung Internet";
            case "org.videolan.vlc": return "VLC";
            case "au.com.shiftyjelly.pocketcasts": return "Pocket Casts";
            default: return "";
        }
    }

    static String category(String pkg) {
        String p = pkg.toLowerCase(Locale.ROOT);
        if (p.matches(".*(browser|chrome|firefox|emmx|opera|duckduckgo|silk).*")) return "browser";
        if (p.matches(".*(podcast|pocketcasts|antennapod|castbox|podkicker).*")) return "podcast";
        if (p.matches(".*(music|audio|poweramp|tidal|deezer|soundcloud|spotify).*")) return "music";
        if (p.matches(".*(video|vlc|movie|plex|hulu|disney|player|kodi|youtube).*")) return "video";
        return "audio";
    }

    private static void triangle(Canvas c, Paint p, int left, int right, int h) {
        Path path = new Path();
        path.moveTo(left, 64-h); path.lineTo(right,64); path.lineTo(left,64+h); path.close();
        c.drawPath(path,p);
    }

    static synchronized Bitmap draw(String pkg) {
        String label = name(pkg);
        String key = category(pkg);
        if (!label.isEmpty() && !key.equals("browser")) key = label;
        Bitmap image = cache.get(key);
        if (image != null) return image;
        image = Bitmap.createBitmap(128,128,Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(image);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        c.drawColor(0xff172c46);
        p.setColor(0xff9ad0ff);
        p.setStrokeWidth(8);
        p.setStrokeCap(Paint.Cap.ROUND);
        switch (key) {
            case "YouTube": case "YouTube Music":
                p.setColor(0xffff0033);
                if (key.equals("YouTube")) c.drawRoundRect(10,26,118,102,18,18,p);
                else {
                    c.drawCircle(64,64,56,p);
                    p.setColor(Color.WHITE); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3);
                    c.drawCircle(64,64,36,p); p.setStyle(Paint.Style.FILL);
                }
                p.setColor(Color.WHITE); triangle(c,p,51,86,20); break;
            case "Spotify":
                p.setColor(0xff1ed760); c.drawCircle(64,64,56,p);
                p.setColor(0xff081810); p.setStyle(Paint.Style.STROKE);
                for (int i=0;i<3;i++) {
                    p.setStrokeWidth(10-i*2);
                    Path wave = new Path();
                    wave.moveTo(29+i*5,46+i*18);
                    wave.quadTo(64,35+i*18,99-i*5,53+i*18);
                    c.drawPath(wave,p);
                }
                break;
            case "Netflix":
                c.drawColor(Color.BLACK); p.setColor(0xffe50914); p.setStrokeWidth(17);
                c.drawLine(41,103,41,25,p); c.drawLine(87,103,87,25,p);
                p.setColor(0xffff2632); c.drawLine(41,25,87,103,p); break;
            case "Prime Video":
                c.drawColor(0xff063d80); p.setColor(Color.WHITE); triangle(c,p,46,91,31);
                p.setStyle(Paint.Style.STROKE); p.setColor(0xff53caff); p.setStrokeWidth(6);
                c.drawArc(14,49,114,106,28,124,false,p); break;
            case "Crunchyroll":
                c.drawColor(0xffff6600); p.setColor(Color.WHITE); c.drawCircle(64,64,51,p);
                p.setColor(0xffff6600); c.drawCircle(73,72,41,p);
                p.setColor(Color.WHITE); c.drawCircle(67,66,29,p);
                p.setColor(0xffff6600); c.drawCircle(79,54,13,p); break;
            case "browser":
                p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(6);
                c.drawCircle(64,64,45,p); c.drawOval(44,19,84,109,p); c.drawLine(19,64,109,64,p); break;
            case "music":
                c.drawCircle(36,91,15,p); c.drawCircle(87,81,15,p);
                c.drawLine(47,91,47,37,p); c.drawLine(98,81,98,27,p); c.drawLine(47,37,98,27,p); break;
            case "video": case "VLC": triangle(c,p,38,100,38); break;
            case "podcast": case "Pocket Casts":
                c.drawRoundRect(48,17,80,74,16,16,p);
                p.setStyle(Paint.Style.STROKE); c.drawArc(34,28,94,90,0,180,false,p);
                c.drawLine(64,90,64,109,p); c.drawLine(47,109,81,109,p); break;
            default:
                for (int i=0;i<5;i++) {
                    int h = 37 - 13*Math.abs(2-i);
                    c.drawLine(24+i*20,64-h,24+i*20,64+h,p);
                }
        }
        cache.put(key,image);
        return image;
    }
}
