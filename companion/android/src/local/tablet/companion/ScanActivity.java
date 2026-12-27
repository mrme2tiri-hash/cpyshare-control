package local.tablet.companion;

import android.app.Activity;
import android.content.Intent;
import android.graphics.*;
import android.hardware.Camera;
import android.os.*;
import android.view.*;
import android.widget.*;
import com.google.zxing.*;
import com.google.zxing.common.*;
import com.google.zxing.qrcode.*;
import java.util.concurrent.*;
import java.io.IOException;

/** Private, offline viewfinder. No image, clipboard or arbitrary URL leaves this activity. */
@SuppressWarnings("deprecation")
public final class ScanActivity extends Activity implements SurfaceHolder.Callback {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Camera camera;
    private SurfaceView surface;
    private TextView message;
    private LinearLayout zoomBar;
    private SeekBar zoom;
    private TextView zoomValue;
    private ScaleGestureDetector pinch;
    private float pinchPosition;
    private boolean resumed;
    private int width, height;

    static Bitmap renderCode(String text) {
        try {
            BitMatrix matrix = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 480, 480);
            int size = matrix.getWidth();
            int[] pixels = new int[size * size];
            for (int y = 0; y < size; y++)
                for (int x = 0; x < size; x++)
                    pixels[y * size + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
            return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888);
        } catch (WriterException error) { throw new IllegalArgumentException("Invalid invite", error); }
    }

    static String decode(byte[] yuv, int width, int height) throws IOException {
        LuminanceSource source = new PlanarYUVLuminanceSource(yuv, width, height, 0, 0, width, height, false);
        try {
            String result = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source))).getText();
            if (result.startsWith("cpyadb/")) LocalAdb.address(result.substring(7));
            else new AudioInvite(result);
            return result.trim();
        } catch (ReaderException e) { return null; }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setBackgroundColor(Color.BLACK);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        body.setFitsSystemWindows(true);
        message = new TextView(this);
        message.setTextColor(Color.WHITE);
        message.setTextSize(18);
        message.setGravity(Gravity.CENTER);
        message.setPadding(24, 32, 24, 32);
        message.setText("Point your camera at the cpyshare QR code");
        body.addView(message);
        FrameLayout frame = new FrameLayout(this);
        body.addView(frame, new LinearLayout.LayoutParams(-1, 0, 1));
        surface = new SurfaceView(this);
        frame.addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        surface.getHolder().addCallback(this);
        zoomBar = new LinearLayout(this);
        zoomBar.setGravity(Gravity.CENTER_VERTICAL);
        zoomBar.setVisibility(View.GONE);
        body.addView(zoomBar, -1, -2);
        zoomValue = new TextView(this);
        zoomValue.setTextColor(Color.WHITE);
        zoomBar.addView(zoomValue);
        zoom = new SeekBar(this);
        zoom.setContentDescription("Camera zoom");
        zoomBar.addView(zoom, new LinearLayout.LayoutParams(0, -2, 1));
        zoom.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {}
            public void onProgressChanged(SeekBar s, int index, boolean user) {
                if (user) setZoom(index);
            }
        });
        pinch = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                pinchPosition = zoom.getProgress();
                return zoomBar.getVisibility() == View.VISIBLE;
            }
            @Override public boolean onScale(ScaleGestureDetector d) {
                pinchPosition = Math.max(0, Math.min(zoom.getMax(),
                        pinchPosition + (d.getScaleFactor() - 1f) * zoom.getMax()));
                int index = Math.round(pinchPosition);
                if (index != zoom.getProgress()) setZoom(index);
                return true;
            }
        });
        surface.setOnTouchListener((v, event) -> { pinch.onTouchEvent(event); return true; });
        Button cancel = new Button(this);
        cancel.setText("Cancel");
        cancel.setOnClickListener(v -> finish());
        body.addView(cancel, -1, -2);
        setContentView(body);
        if (DirectAudioActivity.isTV(this)) AppDialog.navigation(body, true);
    }

    @Override public void surfaceCreated(SurfaceHolder holder) { open(); }
    @Override public void surfaceDestroyed(SurfaceHolder holder) { close(); }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {}
    @Override protected void onResume() { super.onResume(); resumed = true; open(); }
    @Override protected void onPause() { resumed = false; close(); super.onPause(); }
    @Override protected void onDestroy() { worker.shutdownNow(); super.onDestroy(); }

    private void setZoom(int index) {
        if (camera == null) return;
        try {
            Camera.Parameters params = camera.getParameters();
            int level = Math.max(0, Math.min(params.getMaxZoom(), index));
            if (level != params.getZoom()) {
                params.setZoom(level);
                camera.setParameters(params);
            }
            zoom.setProgress(level);
            zoomValue.setText(String.format(java.util.Locale.getDefault(), "  Zoom %.1f×",
                    params.getZoomRatios().get(level) / 100f));
        } catch (RuntimeException unsupported) {
            zoomBar.setVisibility(View.GONE);
        }
    }

    private void close() {
        zoomBar.setVisibility(View.GONE);
        Camera current = camera;
        camera = null;
        if (current != null) current.release();
    }

    private void open() {
        if (!resumed || camera != null || !surface.getHolder().getSurface().isValid()) return;
        try {
            int id = 0;
            Camera.CameraInfo info = new Camera.CameraInfo();
            for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) { id = i; break; }
            }
            Camera.getCameraInfo(id, info);
            camera = Camera.open(id);
            Camera.Parameters params = camera.getParameters();
            Camera.Size chosen = null;
            for (Camera.Size size : params.getSupportedPreviewSizes()) {
                if (chosen == null || Math.abs(size.width - 1280) < Math.abs(chosen.width - 1280))
                    chosen = size;
            }
            width = chosen.width;
            height = chosen.height;
            params.setPreviewSize(width, height);
            params.setPreviewFormat(ImageFormat.NV21);
            if (params.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            camera.setParameters(params);
            int rotation = getWindowManager().getDefaultDisplay().getRotation() * 90;
            int angle = info.facing == Camera.CameraInfo.CAMERA_FACING_BACK
                    ? (info.orientation - rotation + 360) % 360 : (720 - info.orientation - rotation) % 360;
            camera.setDisplayOrientation(angle);
            int w = angle % 180 == 0 ? width : height, h = angle % 180 == 0 ? height : width;
            View frame = (View)surface.getParent();
            float ratio = Math.min((float)frame.getWidth() / w, (float)frame.getHeight() / h);
            if (ratio > 0) surface.setLayoutParams(new FrameLayout.LayoutParams(
                    Math.round(w * ratio), Math.round(h * ratio), Gravity.CENTER));
            camera.setPreviewDisplay(surface.getHolder());
            camera.startPreview();
            if (params.isZoomSupported() && params.getMaxZoom() > 0) {
                zoom.setMax(params.getMaxZoom());
                zoomBar.setVisibility(View.VISIBLE);
                setZoom(params.getZoom());
            }
            request(camera);
        } catch (IOException | RuntimeException error) {
            close();
            message.setText("Camera unavailable. Go back and paste the invite.");
        }
    }

    private void request(Camera current) {
        if (camera != current || !resumed || isFinishing()) return;
        current.setOneShotPreviewCallback((frame, source) -> {
            if (camera != source || !resumed || frame == null) return;
            final int w = width, h = height;
            worker.execute(() -> {
                String value = null;
                try { value = decode(frame, w, h); }
                catch (IOException | RuntimeException invalid) {
                    runOnUiThread(() -> message.setText("Use a valid cpyshare audio invite"));
                }
                final String result = value;
                runOnUiThread(() -> {
                    if (camera != source || !resumed) return;
                    if (result != null) {
                        setResult(RESULT_OK, new Intent().putExtra("invite", result));
                        finish();
                    } else surface.postDelayed(() -> request(source), 120);
                });
            });
        });
    }
}
