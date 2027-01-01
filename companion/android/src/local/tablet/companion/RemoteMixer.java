package local.tablet.companion;

import android.app.Activity;
import android.widget.*;
import com.tananaev.adblib.AdbConnection;
import com.tananaev.adblib.AdbStream;
import java.io.*;
import java.util.concurrent.*;


/** The only remote writes are explicit changes on the current video connection. */
final class RemoteMixer extends LinearLayout {
    private final DirectVideo video;
    private final Palette colors;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    RemoteMixer(Activity owner, DirectVideo video, Palette colors) {
        super(owner);
        this.video = video;
        this.colors = colors;
        setOrientation(VERTICAL);
    }

    void showLevels() {
        removeAllViews();
        AdbConnection adb = video.mixerConnection;
        if (!video.viewOnly()) {
            remote(adb, "Media", 3);
            remote(adb, "Ring", 2);
            remote(adb, "Alarm", 4);
        }
        for (DirectAudioService.Mix mix : DirectAudioService.mixes) {
            if (mix == null || !DirectAudioService.receiving) continue;
            String name = "Audio · " + mix.name;
            SeekBar bar = slider(name, value -> {
                mix.level = value;
                mix.remember.run();
            });
            bar.setMax(100);
            bar.setProgress(mix.level);
            label(bar, name + " · " + mix.level + "%");
        }
        if (getChildCount() == 0) text("No active audio streams");
    }

    private TextView text(String title) {
        TextView t = new TextView(getContext());
        t.setTextColor(colors.ink);
        t.setTextSize(15);
        t.setText(title);
        addView(t);
        return t;
    }

    private void label(SeekBar bar, String title) {
        ((TextView)bar.getTag()).setText(title);
    }

    private SeekBar slider(String name, java.util.function.IntConsumer apply) {
        SeekBar bar = new SeekBar(getContext());
        bar.setTag(text(name));
        bar.setContentDescription(name + " volume");
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(colors.accent));
        bar.setThumbTintList(bar.getProgressTintList());
        addView(bar, -1, Math.round(48 * getResources().getDisplayMetrics().density));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            boolean dragging;
            public void onStartTrackingTouch(SeekBar b) { dragging = true; }
            public void onStopTrackingTouch(SeekBar b) { dragging = false; apply.accept(b.getProgress()); }
            public void onProgressChanged(SeekBar b, int n, boolean user) {
                if (!user) return;
                label(b, name + " · " + n + " / " + b.getMax());
                if (!dragging) apply.accept(n);
            }
        });
        return bar;
    }

    private void remote(AdbConnection adb, String name, int stream) {
        int[] confirmed = {-1};
        SeekBar bar = slider(name, value -> update(adb, name, stream, value, confirmed));
        bar.setId(stream);
        bar.setEnabled(false);
        update(adb, name, stream, -1, confirmed);
    }

    private void update(AdbConnection adb, String name, int stream, int value, int[] confirmed) {
        SeekBar bar = findViewById(stream);
        bar.setEnabled(false);
        int before = confirmed[0];
        if (value >= 0) label(bar, name + " · Applying " + value + "…");
        worker.execute(() -> {
            int[] reading = null;
            try {
                reading = RemoteVolume.change(command -> {
                    if (adb == null || adb != video.mixerConnection) throw new IOException();
                    try (AdbStream shell = adb.open("exec:" + command + "; echo DONE")) {
                        return RemoteVolume.read(new BufferedReader(new InputStreamReader(LocalAdb.reader(shell, null))));
                    }
                }, stream, value, before);
            } catch (Exception unavailable) { /* Closed session or unavailable service. */ }
            int[] result = reading;
            if (value >= 0) AppLog.event(getContext().getApplicationContext(),
                    "Remote mixer · stream=" + stream + " · previous=" + before + " · requested=" + value
                            + " · confirmed=" + (result == null ? "unknown" : result[0]));
            post(() -> {
                if (bar.getParent() != this) return;
                if (result == null || adb != video.mixerConnection) {
                    label(bar, name + " · Unavailable");
                    return;
                }
                confirmed[0] = result[0];
                bar.setMax(result[2]);
                bar.setMin(result[1]);
                bar.setProgress(result[0]);
                bar.setEnabled(true);
                String status = value < 0 || result[0] == value ? ""
                        : result[0] == before ? " · Not applied" : " · Device adjusted";
                label(bar, name + " · " + result[0] + " / " + result[2] + status);
            });
        });
    }

    @Override protected void onDetachedFromWindow() {
        worker.shutdownNow();
        super.onDetachedFromWindow();
    }
}
