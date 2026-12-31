package local.tablet.companion;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.*;
import android.media.*;
import android.media.projection.*;
import android.os.*;
import android.util.DisplayMetrics;
import android.view.*;
import android.widget.Toast;
import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;

/** A single user-approved MediaProjection, one authenticated viewer and no input channel. */
public final class ScreenService extends Service {
    static volatile ScreenService active;
    volatile String invite = "";
    volatile boolean connected;
    private volatile boolean stopped;
    private volatile AudioServer endpoint;
    private volatile int requested = 4;
    private volatile int[] size;
    private MediaProjection projection;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null || "stop".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (active != null) return START_NOT_STICKY;
        try {
            String channel = "screen-share";
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel(channel, "Screen sharing", NotificationManager.IMPORTANCE_LOW));
            PendingIntent open = PendingIntent.getActivity(this, 84, new Intent(this, MainActivity.class).putExtra("pcControls", true).putExtra("shareScreen", true)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE);
            PendingIntent stop = PendingIntent.getService(this, 84, new Intent(this, ScreenService.class)
                    .setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
            Notification card = new Notification.Builder(this, channel).setSmallIcon(android.R.drawable.ic_menu_view)
                    .setContentTitle("Screen sharing").setContentText("Tap to manage sharing")
                    .setContentIntent(open).setOngoing(true)
                    .addAction(new Notification.Action.Builder(null, "Stop sharing", stop).build()).build();
            startForeground(84, card, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            Intent grant = intent.getParcelableExtra("grant");
            projection = getSystemService(MediaProjectionManager.class).getMediaProjection(Activity.RESULT_OK, grant);
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { stopSelf(); }
                @Override public void onCapturedContentResize(int width, int height) {
                    if (width > 0 && height > 0) size = fit(width, height);
                }
            }, main);
            measure();
            active = this;
            new Thread(this::share, "screen-share").start();
        } catch (RuntimeException error) { fail(error, "Android could not start screen capture."); }
        return START_NOT_STICKY;
    }

    private void fail(Exception error, String message) {
        if (stopped) return;
        AppLog.event(this, "Screen sharing · " + ShareNetwork.reason(error));
        main.post(() -> {
            if (stopped) return;
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            stopSelf();
        });
    }

    private void share() {
        String failure = "Connect to a private network and try again.";
        try (AudioServer server = AudioServer.screen(DirectAudioService.localAddress(this))) {
            endpoint = server;
            if (stopped) return;
            invite = "cpyv/" + server.invite.substring(5);
            failure = "Screen invite expired. Start sharing again.";
            try (Socket client = server.accept()) {
                invite = "";
                if (stopped) return;
                connected = true;
                client.setSoTimeout(0);
                failure = "Screen sharing ended. Check the viewer connection and capture permission.";
                new Thread(() -> rates(client), "screen-feedback").start();
                AppLog.event(this, "Screen sharing · viewer connected");
                capture(new DataOutputStream(new BufferedOutputStream(client.getOutputStream(), 65536)));
            }
        } catch (Exception error) { fail(error, failure); }
        finally { stopSelf(); }
    }

    private void rates(Socket client) {
        try {
            InputStream input = client.getInputStream();
            while (!stopped) {
                int value = input.read();
                if (value < 1 || value > 8) break;
                requested = value;
            }
        } catch (IOException ignored) { }
        finally { stopSelf(); }
    }

    static int[] fit(int width, int height) {
        double scale = Math.min(1, 1280.0 / Math.max(width, height));
        return new int[]{Math.max(16, (int)(width * scale) & ~15), Math.max(16, (int)(height * scale) & ~15)};
    }

    private void measure() {
        DisplayMetrics metrics = new DisplayMetrics();
        getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics);
        size = fit(metrics.widthPixels, metrics.heightPixels);
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        if (Build.VERSION.SDK_INT < 34) measure();
    }

    private void capture(DataOutputStream out) throws IOException {
        VirtualDisplay display = null;
        int dpi = getResources().getDisplayMetrics().densityDpi;
        byte[] bytes = new byte[65536];
        try {
            out.writeInt(0x63707631);
            while (!stopped) {
                int[] dim = size;
                int rate = requested;
                MediaFormat format = MediaFormat.createVideoFormat("video/avc", dim[0], dim[1]);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                format.setInteger(MediaFormat.KEY_BIT_RATE, rate * 1000000);
                format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
                format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, 30f);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                MediaCodec encoder = MediaCodec.createEncoderByType("video/avc");
                Surface surface = null;
                try {
                    encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    surface = encoder.createInputSurface();
                    encoder.start();
                    if (display == null) {
                        display = projection.createVirtualDisplay("cpyshare", dim[0], dim[1], dpi,
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);
                        if (display == null) throw new IOException("No display");
                    } else {
                        display.resize(dim[0], dim[1], dpi);
                        display.setSurface(surface);
                    }
                    out.writeLong(Long.MIN_VALUE | dim[0]);
                    out.writeInt(dim[1]);
                    out.flush();
                    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                    while (!stopped && java.util.Arrays.equals(dim, size)) {
                        if (requested != rate) {
                            rate = requested;
                            Bundle change = new Bundle();
                            change.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, rate * 1000000);
                            try { encoder.setParameters(change); }
                            catch (RuntimeException unsupported) { AppLog.event(this, "Screen bitrate change unavailable"); }
                        }
                        int index = encoder.dequeueOutputBuffer(info, 100000);
                        if (index < 0) continue;
                        try {
                            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                            if (info.size == 0) continue;
                            ByteBuffer packet = encoder.getOutputBuffer(index);
                            if (bytes.length < info.size) bytes = new byte[info.size];
                            packet.get(bytes, 0, info.size);
                            boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                            out.writeLong(config ? 1L << 62 : info.presentationTimeUs & ((1L << 61) - 1));
                            out.writeInt(info.size);
                            out.write(bytes, 0, info.size);
                            out.flush();
                        } finally { encoder.releaseOutputBuffer(index, false); }
                    }
                    if (!stopped) display.setSurface(null);
                } finally {
                    encoder.release();
                    if (surface != null) surface.release();
                }
            }
        } finally { if (display != null) display.release(); }
    }

    @Override public void onDestroy() {
        stopped = true;
        active = null;
        AudioServer server = endpoint;
        if (server != null) new Thread(server::close, "screen-close").start();
        if (projection != null) projection.stop();
        AppLog.event(this, "Screen sharing stopped");
        super.onDestroy();
    }
}
