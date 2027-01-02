package local.tablet.companion;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.TextView;
import java.util.ArrayList;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

/** Exercise both sides of the Android 11 switch to WindowInsetsController. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = {29, 30, 34, 35})
public class LaunchTest {
    @Test public void localAddressSuggestionsAndNetworkHealth() throws Exception {
        assertEquals("192.168.8.", AdbSetup.prefix(java.net.InetAddress.getByName("192.168.8.4"),24));
        assertEquals("10.2.", AdbSetup.prefix(java.net.InetAddress.getByName("10.2.4.3"),20));
        assertEquals("", AdbSetup.prefix(java.net.InetAddress.getByName("127.0.0.1"),8));
        assertEquals("", AdbSetup.prefix(java.net.InetAddress.getByName("192.168.1.1"),32));
        assertEquals("Wi-Fi 5 GHz · -79 dBm (weak) · Link 400 Mbps", ConnectionHealth.wifi(-79,5180,400));
        assertEquals("Wi-Fi", ConnectionHealth.wifi(-127,0,-1));
        assertEquals("Interrupted", ConnectionHealth.playback(true,true));
        assertEquals("Uneven", ConnectionHealth.playback(false,true));
        assertEquals("Steady", ConnectionHealth.playback(false,false));
    }

    @Test public void onlyManualPipReturnsToControlsOnce() throws Exception {
        org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication())
                .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
        Intent target = new Intent(RuntimeEnvironment.getApplication(), VideoActivity.class)
                .putExtra("tvAddress", "127.0.0.1");
        try (ActivityController<VideoActivity> controller = Robolectric.buildActivity(VideoActivity.class, target).setup()) {
            VideoActivity activity = controller.get();
            android.content.res.Configuration config = activity.getResources().getConfiguration();
            org.robolectric.shadows.ShadowActivity shadow = org.robolectric.Shadows.shadowOf(activity);
            activity.onPictureInPictureModeChanged(true, config);
            assertNull(shadow.getNextStartedActivity());
            activity.onPictureInPictureModeChanged(false, config);
            java.lang.reflect.Field pending = VideoActivity.class.getDeclaredField("returnToControls");
            pending.setAccessible(true);
            pending.setBoolean(activity, true);
            activity.onPictureInPictureModeChanged(true, config);
            Intent controls = shadow.getNextStartedActivity();
            assertNotNull(controls);
            assertEquals(MainActivity.class.getName(), controls.getComponent().getClassName());
            assertTrue(controls.getBooleanExtra("pcControls", false));
            assertTrue((controls.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
            activity.onPictureInPictureModeChanged(true, config);
            assertNull(shadow.getNextStartedActivity());
        }
    }
    @Test public void bottomControlsOnlyRevealOnArrowAndStayOutOfPip() throws Exception {
        Intent target = new Intent(RuntimeEnvironment.getApplication(), VideoActivity.class)
                .putExtra("tvAddress", "127.0.0.1");
        try (var controller = Robolectric.buildActivity(VideoActivity.class, target).setup()) {
            FullPreview preview = (FullPreview)member(controller.get(), "preview");
            var ready = FullPreview.class.getDeclaredField("ready");
            ready.setAccessible(true);
            ready.setBoolean(preview, true);
            var events = (java.util.Queue<?>)member(preview, "events");
            View toggle = (View)member(preview, "toolbarToggle");
            View bar = (View)member(preview, "bar");
            var compact = (android.view.ViewGroup)member(preview, "compact");
            var lp = (android.widget.FrameLayout.LayoutParams)compact.getLayoutParams();
            assertEquals(android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL, lp.gravity);
            preview.background(false);
            assertEquals(View.GONE, compact.getVisibility());
            ShadowLooper.idleMainLooper(3600, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertEquals(View.GONE, bar.getVisibility());
            assertEquals(View.VISIBLE, compact.getVisibility());
            assertSame(toggle, compact.getChildAt(0));
            View root = (View)compact.getParent();
            root.measure(View.MeasureSpec.makeMeasureSpec(1100, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY));
            root.layout(0, 0, 1100, 1400);
            for (int i = 0; i < 3; i++) {
                View targetButton = compact.getChildAt(i);
                float before = compact.getY();
                float destination = i == 1 ? 4000 : -4000;
                targetButton.dispatchTouchEvent(android.view.MotionEvent.obtain(0,1,0,20,20,0));
                targetButton.dispatchTouchEvent(android.view.MotionEvent.obtain(0,2,2,destination,destination,0));
                targetButton.dispatchTouchEvent(android.view.MotionEvent.obtain(0,3,1,destination,destination,0));
                assertNotEquals(before, compact.getY(), 1f);
                assertTrue(compact.getX() >= 0 && compact.getX() + compact.getWidth() <= root.getWidth());
                assertTrue(compact.getY() >= 0 && compact.getY() + compact.getHeight() <= root.getHeight());
                assertTrue(events.isEmpty());
                assertEquals(View.GONE, bar.getVisibility());
            }
            assertEquals("Show controls", toggle.getContentDescription());
            for (int i : new int[]{1, 2}) {
                View key = compact.getChildAt(i);
                assertTrue(key.getAlpha() < .35f);
                key.dispatchTouchEvent(android.view.MotionEvent.obtain(0,1,0,20,20,0));
                key.dispatchTouchEvent(android.view.MotionEvent.obtain(0,2,1,21,20,0));
                assertEquals(i == 1 ? "Back" : "Home", events.remove());
                assertEquals(View.GONE, bar.getVisibility());
            }
            toggle.performClick();
            assertEquals(View.VISIBLE, bar.getVisibility());
            assertEquals(View.GONE, compact.getVisibility());
            preview.background(true);
            assertEquals(View.GONE, compact.getVisibility());
            assertEquals(View.GONE, bar.getVisibility());
            assertTrue(events.isEmpty());
        }
    }

    @Test public void previewBarKeepsTargetsAndGapsWhenLocked() {
        var config = new android.content.res.Configuration();
        config.fontScale = 1.5f;
        Context c = RuntimeEnvironment.getApplication().createConfigurationContext(config);
        float density = c.getResources().getDisplayMetrics().density;
        int target = Math.round(48 * density), gap = Math.round(6 * density);
        PreviewBar bar = new PreviewBar(c);
        for (String action : new String[]{"Exit", "PiP", "Unlock", "Power", "Back", "Home", "Recents"})
            bar.add(action, new android.widget.Button(c));
        for (int width : new int[]{320, 360, 440, 640}) {
            int pixels = Math.round(width * density);
            bar.measure(View.MeasureSpec.makeMeasureSpec(pixels, View.MeasureSpec.EXACTLY), 0);
            bar.layout(0, 0, pixels, bar.getMeasuredHeight());
            assertTrue(bar.getChildAt(2).getWidth() >= 2 * target);
            assertEquals(width < 440, bar.getChildAt(2).getTop() < bar.getChildAt(0).getTop());
            for (int i = 0; i < bar.getChildCount(); i++) {
                View v = bar.getChildAt(i);
                assertTrue(v.getWidth() >= target && v.getHeight() >= target);
                assertTrue(v.getRight() <= pixels && v.getBottom() <= bar.getHeight());
                for (int j = 0; j < i; j++) {
                    View other = bar.getChildAt(j);
                    assertTrue(v.getLeft() >= other.getRight() + gap || v.getTop() >= other.getBottom() + gap
                            || other.getTop() >= v.getBottom() + gap);
                }
            }
        }
    }

    @Test public void previewTrayRespectsGestureInsetsAndShortLandscapeWindows() throws Exception {
        Intent target = new Intent(RuntimeEnvironment.getApplication(), VideoActivity.class)
                .putExtra("tvAddress", "127.0.0.1");
        try (var controller = Robolectric.buildActivity(VideoActivity.class, target).setup()) {
            FullPreview preview = (FullPreview)member(controller.get(), "preview");
            ((DirectVideo)member(preview, "direct")).lockChanged.accept(new DirectKeys(null));
            VideoDock dock = (VideoDock)member(preview, "dock");
            View bar = (View)member(preview, "bar");
            View tray = (View)bar.getParent();
            View root = (View)tray.getParent();
            View compact = (View)member(preview, "compact");
            float density = root.getResources().getDisplayMetrics().density;
            int inset = Math.round(24 * density);
            root.dispatchApplyWindowInsets(new android.view.WindowInsets.Builder()
                    .setStableInsets(android.graphics.Insets.of(0,0,0,inset)).build());
            assertTrue(compact.getPaddingBottom() >= inset);
            dock.expand(true);
            for (int w : new int[]{320, 640}) {
                int width = Math.round(w * density), height = Math.round((960 - w) * density);
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                root.layout(0,0,width,height);
                assertTrue(dock.getHeight() >= Math.round(48 * density));
                assertTrue(dock.getBottom() <= bar.getTop());
                assertTrue(tray.getTop() + bar.getBottom() <= height - inset);
                assertTrue(bar.getHeight() >= Math.round(48 * density));
            }
        }
    }

    @Test public void diagnosticsExpandOnlyTheRequestedSource() throws Exception {
        try (var screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            var a = screen.get();
            DirectAudioService.active = DirectAudioService.receiving = true;
            DirectAudioService.occupied = DirectAudioService.ready = 3;
            for (int i = 0; i < 2; i++) {
                var mix = new DirectAudioService.Mix();
                mix.name = i == 0 ? "Living room · 192.168.1.1" : "Tablet";
                mix.health = "Steady · 145 ms local delay";
                mix.counters = "Underruns " + i;
                DirectAudioService.mixes[i] = mix;
            }
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            View root = a.findViewById(android.R.id.content);
            find(root, "Show diagnostics").performClick();
            TextView[] details = (TextView[])member(a, "counters");
            assertEquals(View.GONE, details[0].getVisibility());
            find(root, "1 · Living room · Steady · 145 ms local delay  ▾").performClick();
            assertEquals("Underruns 0", details[0].getText().toString());
            assertTrue(details[0].isShown());
            assertFalse(details[1].isShown());
            assertTrue(find(root, "Stop both").isShown());
            assertFalse(((TextView)member(a, "status")).getText().toString().contains("Underruns"));
            DirectAudioService.ready = 2;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertFalse(details[0].isShown());
            find(root, "Hide diagnostics").performClick();
            assertFalse(((View)member(a, "networkInfo")).isShown());
        } finally {
            DirectAudioService.active = DirectAudioService.receiving = false;
            DirectAudioService.occupied = DirectAudioService.ready = 0;
            DirectAudioService.mixes[0] = DirectAudioService.mixes[1] = null;
        }
    }

    @Test public void pipHoldDoesNotSendRemoteInput() throws Exception {
        Intent target = new Intent(RuntimeEnvironment.getApplication(), VideoActivity.class)
                .putExtra("tvAddress", "127.0.0.1");
        try (ActivityController<VideoActivity> controller = Robolectric.buildActivity(VideoActivity.class, target).setup()) {
            VideoActivity activity = controller.get();
            java.lang.reflect.Field field = VideoActivity.class.getDeclaredField("preview");
            field.setAccessible(true);
            FullPreview viewer = (FullPreview)field.get(activity);
            field = FullPreview.class.getDeclaredField("ready");
            field.setAccessible(true);
            field.setBoolean(viewer, true);
            field = FullPreview.class.getDeclaredField("armed");
            field.setAccessible(true);
            java.lang.reflect.Method touch = FullPreview.class.getDeclaredMethod("pipTouch", VideoActivity.class, android.view.MotionEvent.class);
            touch.setAccessible(true);
            float dp = activity.getResources().getDisplayMetrics().density;
            touch.invoke(viewer, activity, android.view.MotionEvent.obtain(0, 0, 0, 30f, 10f, 0));
            ShadowLooper.idleMainLooper(1400, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertFalse(field.getBoolean(viewer));
            ShadowLooper.idleMainLooper(150, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertTrue(field.getBoolean(viewer));
            touch.invoke(viewer, activity, android.view.MotionEvent.obtain(0, 1550, 2, 30f, 10f + 70*dp, 0));
            assertTrue(field.getBoolean(viewer));
            touch.invoke(viewer, activity, android.view.MotionEvent.obtain(0, 1570, 2, 30f, 10f + 85*dp, 0));
            assertFalse(field.getBoolean(viewer));
            field = FullPreview.class.getDeclaredField("events");
            field.setAccessible(true);
            assertTrue(((java.util.Queue<?>)field.get(viewer)).isEmpty());
        }
    }
    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    public void tvRemoteSeparatesToolbarFromDevice() throws Exception {
        Intent target = new Intent(RuntimeEnvironment.getApplication(), VideoActivity.class)
                .putExtra("tvAddress", "127.0.0.1");
        try (ActivityController<VideoActivity> controller = Robolectric.buildActivity(VideoActivity.class, target).setup()) {
            VideoActivity activity = controller.get();
            java.lang.reflect.Field field = VideoActivity.class.getDeclaredField("preview");
            field.setAccessible(true);
            FullPreview viewer = (FullPreview)field.get(activity);
            field = FullPreview.class.getDeclaredField("bar");
            field.setAccessible(true);
            View bar = (View)field.get(viewer);
            field = FullPreview.class.getDeclaredField("ready");
            field.setAccessible(true);
            field.setBoolean(viewer, true);
            field = FullPreview.class.getDeclaredField("events");
            field.setAccessible(true);
            java.util.Queue<?> events = (java.util.Queue<?>)field.get(viewer);
            DirectVideo.Touch encoder = new DirectVideo.Touch();
            for (int code : new int[]{19,20,21,22,23,4,85,126,127}) {
                press(activity, code, 40);
                java.nio.ByteBuffer packet = java.nio.ByteBuffer.wrap(encoder.encode((String)events.remove()));
                assertEquals(code, packet.getInt(2));
                assertTrue(events.isEmpty());
            }
            press(activity, 23, 2000);
            assertEquals(View.VISIBLE, bar.getVisibility());
            press(activity, 22, 40);
            press(activity, 4, 40);
            assertEquals(View.GONE, bar.getVisibility());
            assertTrue(events.isEmpty());
            press(activity, 4, 2000);
            assertEquals("end", events.remove());
        }
    }

    private static void press(VideoActivity activity, int code, int duration) {
        activity.dispatchKeyEvent(new android.view.KeyEvent(0,0,0,code,0));
        activity.dispatchKeyEvent(new android.view.KeyEvent(0,duration,1,code,0));
    }
    @Test public void directVideoBackgroundAndLockControls() throws Exception {
        Intent target = new Intent(RuntimeEnvironment.getApplication(), VideoActivity.class)
                .putExtra("tvAddress", "127.0.0.1");
        try (ActivityController<VideoActivity> controller = Robolectric.buildActivity(VideoActivity.class, target).setup()) {
            VideoActivity activity = controller.get();
            java.lang.reflect.Field field = VideoActivity.class.getDeclaredField("preview");
            field.setAccessible(true);
            FullPreview viewer = (FullPreview)field.get(activity);
            field = FullPreview.class.getDeclaredField("bar");
            field.setAccessible(true);
            android.widget.LinearLayout bar = (android.widget.LinearLayout)field.get(viewer);
            assertEquals(6, bar.getChildCount());
            assertEquals("Exit", ((TextView)bar.getChildAt(0)).getText().toString());
            assertEquals("Press power button", bar.getChildAt(2).getContentDescription());
            for (int i = 0; i < 3; i++) {
                TextView icon = (TextView)bar.getChildAt(3 + i);
                assertEquals("", icon.getText().toString());
                assertEquals(new String[]{"Back","Home","Recents"}[i], icon.getContentDescription());
            }
            assertEquals(View.GONE, bar.getChildAt(1).getVisibility());
            field = FullPreview.class.getDeclaredField("direct");
            field.setAccessible(true);
            DirectVideo stream = (DirectVideo)field.get(viewer);
            stream.lockChanged.accept(new DirectKeys(null));
            assertEquals(View.VISIBLE, bar.getChildAt(1).getVisibility());
            controller.pause();
            assertEquals(View.GONE, bar.getVisibility());
            assertFalse(activity.isFinishing());
            controller.resume();
            stream.lockChanged.accept(null);
            assertEquals(View.GONE, bar.getChildAt(1).getVisibility());
            assertEquals(View.VISIBLE, bar.getVisibility());
        }
    }

    @Test public void screenSharingRequiresExplicitConsent() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            View root = activity.findViewById(android.R.id.content);
            assertTrue(find(root, "View").isSelected());
            assertTrue(find(root, "View screen").isShown());
            assertNull(find(root, "Start sharing"));
            find(root, "Share").performClick();
            assertTrue(find(root, "Share").isSelected());
            assertNull(find(root, "View screen"));
            assertNull(find(root, "Advanced direct video"));
            assertEquals(Palette.Action.START.ink(Palette.dark(activity)),
                    ((TextView)find(root, "Start sharing")).getCurrentTextColor());
            assertNull(find(root, "Stop sharing"));
            find(root, "View").performClick();
            assertTrue(find(root, "View screen").isShown());
            assertNull(find(root, "Stop sharing"));
            activity.onActivityResult(921, android.app.Activity.RESULT_CANCELED, null);
            assertNull(org.robolectric.Shadows.shadowOf(activity).getNextStartedService());
            assertArrayEquals(new int[]{720,1280}, ScreenService.fit(1080,1920));
            assertArrayEquals(new int[]{1280,720}, ScreenService.fit(1920,1080));
        }
    }

    @Test public void directVideoSetupNeedsNoPcOrAudio() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            View root = a.findViewById(android.R.id.content);
            View direct = find(root, "Advanced direct video");
            assertTrue(direct.isEnabled());
            direct.performClick();
            android.app.AlertDialog setup = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(setup.isShowing());
            assertEquals("Show preview", setup.getButton(-1).getText().toString());
            assertNull(find(setup.getWindow().getDecorView(), "Audio codec"));
            View form = setup.getWindow().getDecorView();
            assertTrue(find(form, "Adaptive").isSelected());
            for (VideoMode mode : VideoMode.values()) {
                View segment = find(form, mode.label);
                segment.performClick();
                assertTrue(segment.isSelected());
                assertEquals(0, ((android.widget.LinearLayout.LayoutParams)segment.getLayoutParams()).topMargin);
                android.graphics.drawable.RippleDrawable bg = (android.graphics.drawable.RippleDrawable)segment.getBackground();
                assertEquals(1, bg.getNumberOfLayers());
                assertNotNull(bg.findDrawableByLayerId(android.R.id.mask));
                assertEquals(new Palette(a, Palette.dark(a)).onAccent, ((TextView)segment).getCurrentTextColor());
            }
            find(form,"Quality").performClick();
            assertTrue(find(form, "Quality").isSelected());
            assertNotNull(find(form, VideoMode.QUALITY.description));
            assertEquals("max_size=1280 max_fps=30 video_bit_rate=4000000", VideoMode.LATENCY.options());
            assertEquals("max_size=1280 max_fps=30 video_bit_rate=8000000", VideoMode.QUALITY.options());
            assertNotNull(find(setup.getWindow().getDecorView(), "Pair with code"));
            assertNotNull(find(setup.getWindow().getDecorView(), "Pair with QR code"));
            assertEquals("WIFI:T:ADB;S:studio-test;P:secret;;", AdbSetup.qrPayload("studio-test","secret"));
            assertNull(org.robolectric.Shadows.shadowOf(a).getNextStartedService());
            setup.dismiss();
        }
    }

    private static View rotationIcon(VideoDock dock) {
        ArrayList<View> buttons = new ArrayList<>();
        dock.findViewsWithText(buttons, "Rotate remote device", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        return buttons.isEmpty() ? null : buttons.get(0);
    }

    @Test public void directModeDockAndSavedChoice() throws Exception {
        Intent target = new Intent(RuntimeEnvironment.getApplication(), VideoActivity.class)
                .putExtra("tvAddress", "127.0.0.1");
        try (ActivityController<VideoActivity> controller = Robolectric.buildActivity(VideoActivity.class, target).setup()) {
            VideoActivity a = controller.get();
            String ip = "192.168.1.13";
            String key = SharingDevices.key(ip);
            android.content.SharedPreferences prefs = a.getSharedPreferences("direct", Context.MODE_PRIVATE);
            prefs.edit().putBoolean(key + "VideoQuality", false).apply();
            DirectVideo stream = new DirectVideo(a, new Intent().putExtra("tvAddress", ip));
            assertEquals(VideoMode.LATENCY, stream.mode());
            java.lang.reflect.Field pip = VideoActivity.class.getDeclaredField("pip");
            pip.setAccessible(true);
            pip.setBoolean(a, true);
            VideoDock dock = new VideoDock(a, stream, () -> {});
            a.setContentView(dock);
            dock.expand(true);
            assertFalse(rotationIcon(dock).isEnabled());
            assertFalse(find(dock, "Restore rotation").isEnabled());
            android.view.ViewGroup row = (android.view.ViewGroup)rotationIcon(dock).getParent();
            assertEquals(4, row.getChildCount());
            assertSame(rotationIcon(dock), row.getChildAt(2));
            assertTrue(row.getChildAt(1).getContentDescription().toString().contains("audio streaming"));
            for (int i = 1; i <= 2; i++) {
                assertEquals("", ((TextView)row.getChildAt(i)).getText().toString());
                assertEquals(Math.round(48 * a.getResources().getDisplayMetrics().density),
                        row.getChildAt(i).getLayoutParams().width);
            }
            stream.rotation = new RemoteRotation(a, null);
            dock.expand(true);
            assertTrue(rotationIcon(dock).isEnabled());
            assertFalse(find(dock, "Restore rotation").isEnabled());
            stream.rotation.changed = true;
            dock.expand(true);
            assertTrue(find(dock, "Restore rotation").isEnabled());
            stream.rotation = null;
            dock.expand(true);
            assertFalse(rotationIcon(dock).isEnabled());
            find(dock, "Adaptive").performClick();
            assertEquals(VideoMode.ADAPTIVE, stream.mode());
            assertEquals(VideoMode.ADAPTIVE, VideoMode.saved(prefs, key));
            find(dock, "Quality").performClick();
            assertEquals(VideoMode.QUALITY, stream.mode());
            assertEquals(VideoMode.QUALITY, VideoMode.saved(prefs, key));
            find(dock, "×").performClick();
            assertFalse(dock.expanded());
            Intent invite = new Intent(target).putExtra("screenInvite", "test");
            VideoDock readOnly = new VideoDock(a, new DirectVideo(a, invite), () -> {});
            a.setContentView(readOnly);
            readOnly.expand(true);
            assertNull(rotationIcon(readOnly));
            assertNull(find(readOnly, "Restore rotation"));
        }
    }

    @Test public void adaptationHandlesBacklogRecoveryAndIdle() {
        VideoMode.Rate rate = new VideoMode.Rate();
        assertEquals(4, rate.sample(5000, 0));
        assertEquals(4, rate.sample(6000, 850));
        assertEquals(4, rate.sample(6040, 890));
        assertEquals(2, rate.sample(6080, 930));
        for (int i = 1; i <= 5; i++) assertEquals(2, rate.sample(6080+i*1000, 1080+i*1000));
        assertEquals(3, rate.sample(12080, 7080));
        assertEquals(3, rate.sample(30000, 25000));
    }

    private static Object member(Object target, String name) throws Exception {
        java.lang.reflect.Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    @Test public void floatingInputIsOptInAndCancelsOnMinimize() throws Exception {
        Intent target = new Intent(RuntimeEnvironment.getApplication(), VideoActivity.class)
                .putExtra("tvAddress", "127.0.0.1");
        try (var controller = Robolectric.buildActivity(VideoActivity.class, target).setup()) {
            VideoActivity a = controller.get();
            FullPreview viewer = (FullPreview)member(a, "preview");
            assertFalse(viewer.floatVideo(a));
            var ready = FullPreview.class.getDeclaredField("ready");
            ready.setAccessible(true);
            ready.setBoolean(viewer, true);
            viewer.resize(1000, 500);
            View surface = (View)member(viewer, "video");
            var original = surface.getParent();
            var events = (java.util.Queue<?>)member(viewer, "events");
            assertTrue(viewer.floatVideo(a));
            assertNotSame(original, surface.getParent());
            FloatingPreview window = (FloatingPreview)member(viewer, "floating");
            surface.layout(0,0,500,250);
            surface.dispatchTouchEvent(android.view.MotionEvent.obtain(0,1,0,125f,125f,0));
            surface.dispatchTouchEvent(android.view.MotionEvent.obtain(0,2,1,125f,125f,0));
            assertTrue(events.isEmpty());
            ((View)member(window, "input")).performClick();
            surface.dispatchTouchEvent(android.view.MotionEvent.obtain(0,3,0,125f,125f,0));
            assertEquals("0 1000 500 0 2500 5000", events.remove());
            surface.dispatchTouchEvent(android.view.MotionEvent.obtain(0,4,2,250f,125f,0));
            assertEquals("2 1000 500 0 5000 5000", events.remove());
            var tools = (android.view.ViewGroup)((android.view.ViewGroup)member(window, "body")).getChildAt(0);
            assertEquals("Minimize to bubble", tools.getChildAt(0).getContentDescription());
            assertEquals("Move window", tools.getChildAt(2).getContentDescription());
            tools.getChildAt(0).performClick();
            assertEquals("cancel", events.remove());
            assertFalse(window.acceptsTouch());
            ((View)member(window, "bubble")).performClick();
            assertFalse(window.acceptsTouch());
            assertEquals(0, ((TextView)member(window, "resize")).length());
            var bottom = (android.view.ViewGroup)((View)member(window, "resize")).getParent();
            assertEquals(3, bottom.getChildCount());
            assertSame(member(window, "resize"), bottom.getChildAt(1));
            bottom.getChildAt(0).performClick();
            bottom.getChildAt(2).performClick();
            assertEquals("Back", events.remove());
            assertEquals("Home", events.remove());
            assertFalse(window.acceptsTouch());
            surface.dispatchTouchEvent(android.view.MotionEvent.obtain(0,5,0,125f,125f,0));
            surface.dispatchTouchEvent(android.view.MotionEvent.obtain(0,6,1,125f,125f,0));
            assertTrue(events.isEmpty());
            ((View)member(window, "input")).performClick();
            assertEquals("Touch on", ((TextView)member(window, "resize")).getText().toString());
            surface.dispatchTouchEvent(android.view.MotionEvent.obtain(0,7,0,125f,125f,0));
            surface.dispatchTouchEvent(android.view.MotionEvent.obtain(0,8,1,125f,125f,0));
            assertEquals("0 1000 500 0 2500 5000", events.remove());
            assertEquals("1 1000 500 0 2500 5000", events.remove());
            viewer.fullscreen();
            assertSame(original, surface.getParent());
            assertFalse(viewer.floating());
            assertTrue(events.isEmpty());
        }
    }

    @Test public void viewOnlyOverlayOmitsInputAndClosesWithSession() throws Exception {
        Intent target = new Intent(RuntimeEnvironment.getApplication(), VideoActivity.class)
                .putExtra("tvAddress", "127.0.0.1").putExtra("screenInvite", "test");
        try (var controller = Robolectric.buildActivity(VideoActivity.class, target).setup()) {
            VideoActivity a = controller.get();
            FullPreview viewer = (FullPreview)member(a, "preview");
            var ready = FullPreview.class.getDeclaredField("ready");
            ready.setAccessible(true);
            ready.setBoolean(viewer, true);
            viewer.resize(500, 1000);
            assertTrue(viewer.floatVideo(a));
            FloatingPreview window = (FloatingPreview)member(viewer, "floating");
            assertNull(((View)member(window, "input")).getParent());
            assertEquals(1, ((android.view.ViewGroup)((View)member(window, "resize")).getParent()).getChildCount());
            var tools = (android.view.ViewGroup)((android.view.ViewGroup)member(window, "body")).getChildAt(0);
            assertEquals("Minimize to bubble", tools.getChildAt(0).getContentDescription());
            assertEquals("Move window", tools.getChildAt(2).getContentDescription());
            window.size(1000, 500);
            assertFalse(window.acceptsTouch());
            viewer.dismiss();
            assertFalse(viewer.floating());
            assertFalse(((View)member(window, "frame")).isAttachedToWindow());
        }
    }

    @Test public void rotationCancelsTouchesAndRemapsTheNewFrame() throws Exception {
        Intent target = new Intent(RuntimeEnvironment.getApplication(), VideoActivity.class)
                .putExtra("tvAddress", "127.0.0.1");
        try (ActivityController<VideoActivity> controller = Robolectric.buildActivity(VideoActivity.class, target).setup()) {
            VideoActivity a = controller.get();
            java.lang.reflect.Field field = VideoActivity.class.getDeclaredField("preview");
            field.setAccessible(true);
            FullPreview viewer = (FullPreview)field.get(a);
            field = FullPreview.class.getDeclaredField("ready");
            field.setAccessible(true);
            field.setBoolean(viewer, true);
            field = FullPreview.class.getDeclaredField("video");
            field.setAccessible(true);
            View surface = (View)field.get(viewer);
            surface.layout(0, 0, 1000, 1000);
            field = FullPreview.class.getDeclaredField("events");
            field.setAccessible(true);
            java.util.Queue<?> events = (java.util.Queue<?>)field.get(viewer);
            field = FullPreview.class.getDeclaredField("bar");
            field.setAccessible(true);
            View bar = (View)field.get(viewer);
            viewer.background(false);
            ShadowLooper.idleMainLooper(3600, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertEquals(View.GONE, bar.getVisibility());
            surface.layout(0, 0, 1000, 1000);
            viewer.resize(1000, 500);
            surface.dispatchTouchEvent(android.view.MotionEvent.obtain(0, 1, 0, 250f, 375f, 0));
            assertEquals("0 1000 500 0 2500 2500", events.remove());
            assertEquals(View.GONE, bar.getVisibility());
            viewer.resize(500, 1000);
            assertEquals("cancel", events.remove());
            surface.dispatchTouchEvent(android.view.MotionEvent.obtain(0, 2, 1, 250f, 375f, 0));
            assertTrue(events.isEmpty());
            surface.dispatchTouchEvent(android.view.MotionEvent.obtain(0, 3, 0, 375f, 250f, 0));
            assertEquals("0 500 1000 0 2500 2500", events.remove());
            viewer.background(true);
            assertEquals("cancel", events.remove());
            viewer.resize(1000, 500);
            assertTrue(events.isEmpty());
        }
    }

    @Test public void directVideoRotationAndTouchPackets() throws Exception {
        assertArrayEquals(new int[]{1280,720}, DirectVideo.dimensions(Long.MIN_VALUE | 1280,720));
        assertArrayEquals(new int[]{720,1280}, DirectVideo.dimensions(0x8000000100000000L | 720,1280));
        try { DirectVideo.dimensions(0,720); fail(); } catch (java.io.IOException expected) {}
        DirectVideo.Touch touch = new DirectVideo.Touch();
        java.nio.ByteBuffer power = java.nio.ByteBuffer.wrap(touch.encode("Power"));
        assertEquals(28, power.remaining());
        for (int action = 0; action < 2; action++) {
            assertEquals(0, power.get());
            assertEquals(action, power.get());
            assertEquals(26, power.getInt());
            assertEquals(0L, power.getLong());
        }
        java.nio.ByteBuffer down = java.nio.ByteBuffer.wrap(touch.encode("0 1280 720 3 5000 10000"));
        assertEquals(32, down.remaining());
        assertEquals(2, down.get());
        assertEquals(0, down.get());
        assertEquals(3L, down.getLong());
        assertEquals(640, down.getInt());
        assertEquals(719, down.getInt());
        assertEquals(1280, down.getShort());
        assertEquals(720, down.getShort());
        assertEquals(-1, down.getShort());
        assertEquals(32, touch.encode("261 1280 720 3 5000 10000 4 200 200").length);
        assertEquals(64, touch.encode("2 1280 720 3 2000 2000 4 300 300").length);
        assertEquals(64, touch.encode("cancel").length);
        assertEquals(0, touch.encode("cancel").length);
        assertEquals(28, touch.encode("Back").length);
    }

    @Test public void overlaySettingsReturnWithoutPermissionShowsManualSteps() {
        Intent target = new Intent(RuntimeEnvironment.getApplication(), VideoActivity.class)
                .putExtra("tvAddress", "127.0.0.1");
        try (var controller = Robolectric.buildActivity(VideoActivity.class, target).setup()) {
            org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(false);
            controller.get().onActivityResult(74, android.app.Activity.RESULT_CANCELED, null);
            var guide = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            TextView message = guide.findViewById(android.R.id.message);
            String text = message.getText().toString();
            assertTrue(text.contains("Special app access"));
            assertTrue(text.contains("Allow restricted settings"));
            assertTrue(text.contains("appear on top"));
            assertEquals("Check permission", guide.getButton(-1).getText().toString());
            guide.dismiss();
        }
    }

    @Test public void previewTipsRememberAcknowledgmentAndRemainInHelp() {
        try (var controller = Robolectric.buildActivity(android.app.Activity.class).setup()) {
            var owner = controller.get();
            var guide = PreviewGuide.show(owner, "direct", true, false, true, true);
            TextView body = guide.findViewById(android.R.id.message);
            assertTrue(body.getText().toString().contains("Hold PiP"));
            assertTrue(body.getText().toString().contains("resize"));
            guide.getButton(-1).performClick();
            ShadowLooper.idleMainLooper();
            assertNull(PreviewGuide.show(owner, "direct", true, false, true, true));
            var shared = PreviewGuide.show(owner, "view", true, true, false, false);
            body = shared.findViewById(android.R.id.message);
            assertFalse(body.getText().toString().contains("Home"));
            assertFalse(body.getText().toString().contains("PiP"));
            shared.dismiss();
            Help.faq(owner);
            var faq = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            find(faq.getWindow().getDecorView(), "Preview controls and gestures").performClick();
            assertNotSame(faq, org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog());
        }
    }

    @Test public void saveLogUsesTextDocumentPicker() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity screen = controller.get();
            Help.faq(screen);
            android.app.AlertDialog faq = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertEquals("Save log", faq.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).getText().toString());
            faq.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick();
            ShadowLooper.idleMainLooper();
            android.app.AlertDialog about = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertEquals("Save log", about.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).getText().toString());
            about.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick();
            ShadowLooper.idleMainLooper();
            Intent save = org.robolectric.Shadows.shadowOf(screen).getNextStartedActivity();
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, save.getAction());
            assertEquals("text/plain", save.getType());
            assertTrue(save.getStringExtra(Intent.EXTRA_TITLE).endsWith(".txt"));
        }
    }

    @Test public void diagnosticsRotateAndExportInOrder() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        java.io.File file = new java.io.File(app.getNoBackupFilesDir(), "app-events.txt");
        AppLog.append(app, 1, "First event");
        try (java.io.RandomAccessFile log = new java.io.RandomAccessFile(file, "rw")) {
            log.setLength(1024 * 1024);
        }
        AppLog.append(app, 2, "Second event");
        assertTrue(file.length() < 1024);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        AppLog.write(app, out);
        String report = out.toString("UTF-8");
        assertTrue(report.contains("cpyshare app log"));
        assertTrue(report.contains("First event"));
        assertTrue(report.indexOf("Second event") > report.indexOf("First event"));
    }

    @Test public void previewDoubleTapAndHideKeepTarget() throws Exception {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            java.lang.reflect.Field picture = MainActivity.class.getDeclaredField("picture");
            picture.setAccessible(true);
            View view = (View) picture.get(activity);
            view.setVisibility(View.VISIBLE);
            view.setEnabled(true);
            int[] clicks = {0};
            view.setOnClickListener(v -> clicks[0]++);
            for (int i = 0; i < 2; i++) {
                long time = 1000 + i * 120;
                for (int action : new int[]{0, 1}) {
                    android.view.MotionEvent e = android.view.MotionEvent.obtain(time, time + action * 30, action, 10, 10, 0);
                    view.dispatchTouchEvent(e);
                    e.recycle();
                }
                assertEquals(i, clicks[0]);
            }
            org.json.JSONObject target = new org.json.JSONObject().put("profile", "tablet");
            java.lang.reflect.Field state = MainActivity.class.getDeclaredField("state");
            state.setAccessible(true);
            state.set(activity, target);
            java.lang.reflect.Field preview = MainActivity.class.getDeclaredField("preview");
            preview.setAccessible(true);
            preview.set(activity, new MirrorPreview());
            java.lang.reflect.Method hide = MainActivity.class.getDeclaredMethod("stopPreview");
            hide.setAccessible(true);
            hide.invoke(activity);
            assertFalse(activity.isFinishing());
            assertSame(target, state.get(activity));
            assertEquals(View.GONE, view.getVisibility());
            assertNull(preview.get(activity));
        }
    }

    @Test public void mirrorPreviewNeedsAnotherLiveDevice() throws Exception {
        org.json.JSONObject state = new org.json.JSONObject().put("profile","tablet");
        for (String key : new String[]{"other","video","mirror","liveVideo","mirrorPreview"}) {
            assertFalse(MirrorPreview.eligible(state));
            state.put(key,true);
        }
        assertTrue(MirrorPreview.eligible(state));
        state.put("other",false);
        assertFalse(MirrorPreview.eligible(state));
        assertFalse(MirrorPreview.remote("127.0.0.1"));
        assertFalse(MirrorPreview.remote("localhost"));
        assertTrue(MirrorPreview.remote(""));
    }

    @Test public void backupRestoresPreferencesWithoutAuthority() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        android.content.SharedPreferences p = c.getSharedPreferences("direct",0);
        String ip = "192.168.1.8", key = SharingDevices.key(ip)+"Name";
        p.edit().putString("secret","test-secret").putBoolean("remoteMedia",true)
                .putBoolean("autoSync",false).putInt("channels",2)
                .putStringSet("sharingDevices",java.util.Collections.singleton(ip))
                .putString(key,"Tablet").apply();
        org.json.JSONObject data = new org.json.JSONObject(SettingsBackup.snapshot(c).toString());
        assertFalse(data.toString().contains("test-secret"));
        assertFalse(data.has("remoteMedia"));
        p.edit().clear().apply();
        data.put("channels",99);
        try { SettingsBackup.prepare(c,data); fail(); } catch (java.io.IOException expected) {}
        assertFalse(p.contains("autoSync"));
        data.put("channels",2).put("remoteMedia",true);
        SettingsBackup.prepare(c,data).run();
        assertEquals("Tablet",p.getString(key,""));
        assertFalse(p.getBoolean("autoSync",true));
        assertFalse(p.contains("remoteMedia"));
        assertEquals(2,p.getInt("channels",0));
    }
    private static View find(View root, String text) {
        ArrayList<View> matches = new ArrayList<>();
        root.findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT);
        for (View view : matches) {
            if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) return view;
        }
        return null;
    }

    @Test public void directAudioOpensWithoutPairingAndChecksInvites() throws Exception {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            assertTrue(find(root, "Connect").isEnabled());
            assertNull(find(root,"Start sharing"));
            find(root, "Share").performClick();
            assertTrue(find(root, "Start sharing").isEnabled());
            assertNull(find(root, "Connect"));
            find(root, "Listen").performClick();
            assertTrue(find(root, "Connect").isEnabled());
            assertFalse(DirectAudioService.active);
            assertNull(find(root, "Copy one-time invite"));
            String suffix = "/35000/" + "a".repeat(64) + "/" + "f".repeat(32);
            assertEquals(35000, new AudioInvite("cpy1/192.168.0.5" + suffix).port);
            for (String host : new String[]{"localhost", "127.0.0.1", "192.0.2.1", "10.0.1", "10.0.0.256"}) {
                try {
                    new AudioInvite("cpy1/" + host + suffix);
                    fail("Accepted invalid host");
                } catch (java.io.IOException expected) {}
            }
        }
    }

    private static void checkScreen(MainActivity activity, String route, String theme) throws Exception {
        View root = activity.findViewById(android.R.id.content);
        String status = route != null ? route + " link ready to pair" : "Pair to manage mirroring sessions on Linux.";
        // SessionStore reads on a worker thread and posts its result to the UI.
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (find(root, status) == null && System.nanoTime() < deadline) {
            Thread.sleep(10);
            ShadowLooper.idleMainLooper();
        }
        assertFalse(activity.isFinishing());
        assertNotNull(status, find(root, status));
        assertNotNull(find(root, "Theme · " + theme));
        assertTrue(find(root, "Backup and restore").isEnabled());
        assertNotNull(find(root, "Audio streaming"));
        assertNotNull(find(root, "Pairing required"));
        assertNotNull(find(root, "PC dashboard"));
        assertFalse(find(root, "Not paired").isEnabled());
        if (route == null) assertNull(find(root, "Pair"));
        else assertTrue(find(root, "Pair").isEnabled());
        ArrayList<View> warnings = new ArrayList<>();
        root.findViewsWithText(warnings, "someone else’s Wi-Fi", View.FIND_VIEWS_WITH_TEXT);
        assertEquals("Legacy 5555".equals(route) || "Unverified Wi-Fi".equals(route),
                warnings.stream().anyMatch(View::isShown));
    }

    private static void launch(boolean usb, int choice, String theme) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("appearance", Context.MODE_PRIVATE).edit().putInt("theme", choice).commit();
        Intent icon = new Intent(context, MainActivity.class)
                .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Intent pair = new Intent(context, MainActivity.class)
                .putExtra("port", 40200).putExtra("fingerprint", "0".repeat(64));
        try (ActivityController<MainActivity> controller =
                     Robolectric.buildActivity(MainActivity.class, usb ? pair : icon).setup()) {
            checkScreen(controller.get(), usb ? "USB" : null, theme);
            if (!usb) {
                // Pair device also needs to work while the singleTop activity is already open.
                controller.newIntent(pair);
                checkScreen(controller.get(), "USB", theme);
            }
        }
    }

    @Test public void wirelessAndLegacyPairing() throws Exception {
        Intent pairing = new Intent(RuntimeEnvironment.getApplication(), MainActivity.class)
                .putExtra("port", 40200).putExtra("fingerprint", "0".repeat(64));
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(
                MainActivity.class, new Intent(pairing).putExtra("transport", "wifi")).setup()) {
            checkScreen(controller.get(), "Wi-Fi", "Follow system");
            controller.newIntent(new Intent(pairing).putExtra("transport", "legacy"));
            checkScreen(controller.get(), "Legacy 5555", "Follow system");
            controller.newIntent(new Intent(pairing).putExtra("transport", "unverified"));
            checkScreen(controller.get(), "Unverified Wi-Fi", "Follow system");
            controller.newIntent(new Intent(pairing).putExtra("transport", "usb"));
            checkScreen(controller.get(), "USB", "Follow system");
        }
    }

    @Test public void keypadNeedsAnActiveAuthorizedMirror() throws Exception {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            checkScreen(a, null, "Follow system");
            View root = a.findViewById(android.R.id.content);
            View integration = find(root, "Audio Share integration");
            View keys = find(root, "PIN or password"), power = find(root, "Send Power button");
            assertTrue(keys.isShown() && power.isShown());
            assertFalse(keys.isEnabled() || power.isEnabled());
            org.json.JSONObject state = new org.json.JSONObject().put("name","Tablet")
                    .put("profile","tablet").put("other",true).put("devices",new org.json.JSONArray());
            for (String key : new String[]{"token", "online", "state"}) {
                java.lang.reflect.Field field = MainActivity.class.getDeclaredField(key);
                field.setAccessible(true);
                field.set(a, key.equals("token") ? "demo" : key.equals("online") ? Boolean.TRUE : state);
            }
            java.lang.reflect.Method render = MainActivity.class.getDeclaredMethod("render");
            render.setAccessible(true);
            state.put("liveVideo", true);
            render.invoke(a);
            assertTrue(power.isEnabled());
            assertFalse(keys.isEnabled());
            state.put("keypad", true);
            render.invoke(a);
            assertTrue(keys.isEnabled());
            assertFalse(integration.isShown());
            java.lang.reflect.Field online = MainActivity.class.getDeclaredField("online");
            online.setAccessible(true);
            online.set(a, false);
            render.invoke(a);
            assertFalse(keys.isEnabled() || power.isEnabled());
            assertTrue(integration.isShown());
        }
    }

    @Test public void audioControlsTrackPcInstallation() throws Exception {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            checkScreen(activity, null, "Follow system");
            org.json.JSONObject state = new org.json.JSONObject().put("playback", true);
            for (String key : new String[]{"token", "online", "state"}) {
                java.lang.reflect.Field field = MainActivity.class.getDeclaredField(key);
                field.setAccessible(true);
                field.set(activity, key.equals("token") ? "demo" : key.equals("online") ? Boolean.TRUE : state);
            }
            java.lang.reflect.Method render = MainActivity.class.getDeclaredMethod("render");
            render.setAccessible(true);
            render.invoke(activity);
            View root = activity.findViewById(android.R.id.content);
            View button = find(root, "Install Audio Share on PC");
            assertTrue(button.isShown() && button.isEnabled());
            assertTrue(find(root, "Duplicate audio").isShown());
            assertTrue(find(root, "Device → PC").isShown());
            android.view.ViewGroup floor = (android.view.ViewGroup) find(root, "Keep volume above 0").getParent();
            assertSame(find(root, "Audio").getParent(), floor.getParent());
            View on = find(floor, "ON"), off = find(floor, "OFF");
            assertFalse(on.isEnabled() || off.isEnabled()); // Older PC
            state.put("floor", false);
            render.invoke(activity);
            assertTrue(on.isEnabled() && off.isSelected());
            state.put("floor", true);
            render.invoke(activity);
            assertTrue(off.isEnabled() && on.isSelected());
            state.put("floorOverride", true);
            render.invoke(activity);
            assertTrue(on.isSelected());
            assertFalse(on.isEnabled() || off.isEnabled());
            View mirror = (View) find(root, "Session controls").getParent();
            View streaming = (View) find(root, "Video").getParent();
            android.view.ViewGroup cards = (android.view.ViewGroup) mirror.getParent();
            assertEquals(cards.indexOfChild(mirror) + 1, cards.indexOfChild(streaming));
            assertSame(find(root, "Audio").getParent(), find(root, "Edit audio settings").getParent());
            assertSame(find(root, "Audio").getParent(), find(root, "Audio Share integration").getParent().getParent().getParent());
            assertSame(find(root, "Video").getParent(), find(root, "Edit video settings").getParent());
            assertSame(find(root, "Mic & camera").getParent(), find(root, "Install Webcam on PC").getParent());
            assertSame(find(root, "Mic & camera").getParent(), find(root, "Microphone").getParent().getParent());
            View webcamHint = find(root, "Review installation and approve root access on the PC only. Use at your own risk. Prefer USB or secure Wireless debugging.");
            View installCamera = find(root, "Install Webcam on PC");
            assertTrue(installCamera.isShown() && installCamera.isEnabled());
            state.put("webcamInstalled", true);
            render.invoke(activity);
            assertFalse(installCamera.isShown());
            assertTrue(webcamHint.isShown());
            state.put("webcamReady", true);
            render.invoke(activity);
            assertFalse(webcamHint.isShown());
            state.put("installing", true);
            render.invoke(activity);
            assertFalse(button.isEnabled());
            state.put("server", true).put("installing", false);
            render.invoke(activity);
            assertFalse(button.isShown());

            // Android can stop listening without triggering another start on the next poll.
            java.lang.reflect.Method follow = MainActivity.class.getDeclaredMethod("followShare");
            follow.setAccessible(true);
            state.put("share", true).put("shareSession", "first");
            follow.invoke(activity);
            org.robolectric.shadows.ShadowActivity started = org.robolectric.Shadows.shadowOf(activity);
            assertEquals(SpeakerService.class.getName(), started.getNextStartedService().getComponent().getClassName());
            follow.invoke(activity);
            assertNull(started.getNextStartedService());
            state.put("shareSession", "second");
            follow.invoke(activity);
            assertNotNull(started.getNextStartedService());
            state.put("share", false);
            SpeakerService.active = true;
            try {
                follow.invoke(activity);
                assertEquals(SpeakerService.class.getName(), started.getNextStoppedService().getComponent().getClassName());
            } finally { SpeakerService.active = false; }
        }
    }

    private static View awaitText(View root, String text) throws Exception {
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (find(root, text) == null && System.nanoTime() < deadline) {
            Thread.sleep(10);
            ShadowLooper.idleMainLooper();
        }
        View match = find(root, text);
        assertNotNull(text, match);
        return match;
    }

    @Test public void oldBuildOffersPairingInsteadOfLoopingOnDeadLink() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        SessionStore.clear(c);
        c.getSharedPreferences("session", Context.MODE_PRIVATE).edit().putString("data","legacy").commit();
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            View root = controller.get().findViewById(android.R.id.content);
            awaitText(root, "Companion updated. Pair again to restore controls.");
            assertNull(find(root, "Reconnecting…"));
            assertNotNull(find(root, "Mirroring controls"));
            assertTrue(find(root, "PIN or password").isShown());
            assertFalse(find(root, "PIN or password").isEnabled());
            assertFalse(find(root, "Edit video settings").isEnabled());
            assertTrue(find(root, "Audio streaming").isEnabled());
            assertNotNull(find(root, "Pairing required"));
            assertNotNull(find(root, "PC dashboard"));
            assertFalse(find(root, "Not paired").isEnabled());
            assertNull(find(root, "Pair"));
            controller.newIntent(new Intent(c, MainActivity.class)
                    .putExtra("port", 40555).putExtra("fingerprint", "a".repeat(64)));
            checkScreen(controller.get(), "USB", "Follow system");
        } finally { SessionStore.clear(c); }
    }

    @Test public void offlineRetryAndReturnToMirroringUseCurrentSession() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        // A malformed test pin fails locally, before a socket can connect.
        SessionStore.save(c, 40555, "invalid", "first");
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            View root = controller.get().findViewById(android.R.id.content);
            assertTrue(awaitText(root, "Retry controls").isEnabled());
            assertNotNull(find(root, "Controls offline"));
            assertNotNull(find(root, "Mirroring controls"));
            assertTrue(find(root, "PIN or password").isShown());
            assertFalse(find(root, "PIN or password").isEnabled());
            assertFalse(find(root, "Edit video settings").isEnabled());
            assertTrue(find(root, "Audio streaming").isEnabled());
            assertTrue(SessionStore.current("first"));
            controller.pause();
            SessionStore.save(c, 40666, "invalid", "second");
            controller.resume();
            awaitText(root, "Retry controls");
            java.lang.reflect.Field field = MainActivity.class.getDeclaredField("port");
            field.setAccessible(true);
            assertEquals(40666, field.getInt(controller.get()));
            assertTrue(SessionStore.current("second"));
            controller.newIntent(new Intent(c, MainActivity.class)
                    .putExtra("port", 40777).putExtra("fingerprint", "b".repeat(64)));
            checkScreen(controller.get(), "USB", "Follow system");
            assertNull(find(root, "Retry controls"));
        } finally { SessionStore.clear(c); }
    }

    @Test @Config(qualifiers="w320dp-h640dp")
    public void compactHelpKeepsTouchTargetAndButtonGaps() throws Exception {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            View root = controller.get().findViewById(android.R.id.content);
            checkScreen(controller.get(), null, "Follow system");
            assertSame(find(root, "Mirroring controls").getParent(), find(root, "Audio streaming").getParent());
            assertEquals(-1, find(root, "Theme · Follow system").getLayoutParams().width);
            View badge = find(root, "?");
            float density = root.getResources().getDisplayMetrics().density;
            assertEquals(Math.round(48 * density), badge.getLayoutParams().width);
            assertTrue(badge.getBackground() instanceof android.graphics.drawable.InsetDrawable);
            android.graphics.Rect pad = new android.graphics.Rect();
            badge.getBackground().getPadding(pad);
            assertEquals(Math.round(13 * density), pad.left);
            View faq = find(root, "FAQ & Help");
            assertEquals(Math.round(6 * density), ((android.view.ViewGroup.MarginLayoutParams)
                    faq.getLayoutParams()).topMargin);
        }
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    public void tvFocusSkipsSummaryAndDoesNotZoom() throws Exception {
        Intent intent = new Intent(RuntimeEnvironment.getApplication(), MainActivity.class).putExtra("pcControls", true);
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class, intent).setup()) {
            checkScreen(controller.get(), null, "Follow system");
            View root = controller.get().findViewById(android.R.id.content);
            View summary = find(root, "Pair to manage mirroring sessions on Linux.");
            assertFalse(summary.isFocusable());
            for (String action : new String[]{"Audio streaming", "FAQ & Help"}) {
                View button = find(root, action);
                assertTrue(button.requestFocusFromTouch());
                assertNotNull(button.getForeground());
                assertEquals(1f, button.getScaleX(), 0f);
                assertEquals(1f, button.getScaleY(), 0f);
            }
        }
    }

    @Test public void appIcon() throws Exception { launch(false, 0, "Follow system"); }
    @Test public void usbPairing() throws Exception { launch(true, 0, "Follow system"); }
    @Test public void savedLightMode() throws Exception { launch(true, 1, "Light"); }
    @Test public void savedDarkMode() throws Exception { launch(false, 2, "AMOLED Dark"); }
}
