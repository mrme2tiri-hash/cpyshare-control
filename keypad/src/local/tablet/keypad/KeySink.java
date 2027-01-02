package local.tablet.keypad;

import android.os.SystemClock;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import java.lang.reflect.Method;

// Runs as the already authorized ADB shell, never installed on the target.
// Read one key at a time from the bound transport. No text or keys in argv.
public final class KeySink {
    private static Object windows, input;
    private static Method locked, inject;

    private static boolean locked() throws Exception {
        return Boolean.TRUE.equals(locked.invoke(windows));
    }

    private static KeyEvent[] events(int key) {
        if (key == 8 || key == 13) {
            int code = key == 8 ? KeyEvent.KEYCODE_DEL : KeyEvent.KEYCODE_ENTER;
            return new KeyEvent[]{new KeyEvent(KeyEvent.ACTION_DOWN, code),
                                  new KeyEvent(KeyEvent.ACTION_UP, code)};
        }
        if (key < 32 || key > 126) return null;
        return KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(new char[]{(char)key});
    }

    private static long down;
    private static MotionEvent last;

    private static void dispatch(InputEvent event) throws Exception {
        if (!Boolean.TRUE.equals(inject.invoke(input, event, 0))) throw new IllegalStateException();
    }

    private static void cancel() throws Exception {
        if (last == null) return;
        last.setAction(MotionEvent.ACTION_CANCEL);
        dispatch(last);
        last.recycle();
        last = null;
    }

    private static void touch() throws Exception {
        Class<?> displays = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object manager = displays.getMethod("getInstance").invoke(null);
        Method info = displays.getMethod("getDisplayInfo", int.class);
        java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
        System.out.println("ready");
        String line;
        int w = 0, h = 0;
        try {
            while ((line = reader.readLine()) != null) {
                if (line.equals("cancel") || locked()) { cancel(); continue; }
                int key = line.equals("Back") ? KeyEvent.KEYCODE_BACK :
                        line.equals("Home") ? KeyEvent.KEYCODE_HOME :
                        line.equals("Recents") ? KeyEvent.KEYCODE_APP_SWITCH : 0;
                if (key != 0) {
                    cancel();
                    dispatch(new KeyEvent(KeyEvent.ACTION_DOWN, key));
                    dispatch(new KeyEvent(KeyEvent.ACTION_UP, key));
                    continue;
                }
                String[] fields = line.split(" ");
                int count = fields.length / 3 - 1;
                int action = Integer.parseInt(fields[0]);
                int kind = action & 255;
                if (count < 1 || count > 5 || (action >> 8) >= count) return;
                if (kind == MotionEvent.ACTION_DOWN) {
                    cancel();
                    Object display = info.invoke(manager, 0);
                    w = display.getClass().getField("logicalWidth").getInt(display);
                    h = display.getClass().getField("logicalHeight").getInt(display);
                    down = SystemClock.uptimeMillis();
                } else if (last == null) continue;
                float ratio = Float.parseFloat(fields[1]) / Float.parseFloat(fields[2]);
                if (Math.abs(ratio * h / w - 1) > .05f) { cancel(); continue; }
                MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
                MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
                for (int i = 0; i < count; i++) {
                    int offset = 3 + i * 3;
                    props[i] = new MotionEvent.PointerProperties();
                    props[i].id = Integer.parseInt(fields[offset]);
                    props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
                    coords[i] = new MotionEvent.PointerCoords();
                    coords[i].x = Float.parseFloat(fields[offset+1]) * (w-1) / 10000;
                    coords[i].y = Float.parseFloat(fields[offset+2]) * (h-1) / 10000;
                    coords[i].pressure = kind == MotionEvent.ACTION_UP ? 0 : 1;
                    coords[i].size = 1;
                }
                if (last != null) last.recycle();
                last = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count,
                        props, coords, 0, 0, 1, 1, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
                dispatch(last);
                if (kind == MotionEvent.ACTION_UP) { last.recycle(); last = null; }
            }
        } finally { cancel(); }
    }

    // DisplayInfo alone can lag the power service, especially during doze.
    private static Boolean interactive() {
        try {
            Object binder = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "power");
            Object power = Class.forName("android.os.IPowerManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
            return (Boolean)Class.forName("android.os.IPowerManager")
                    .getMethod("isInteractive").invoke(power);
        } catch (Exception unavailable) { return null; }
    }

    private static int displayState(Object display) {
        try { return display.getClass().getField("state").getInt(display); }
        catch (ReflectiveOperationException ignored) { return android.view.Display.STATE_UNKNOWN; }
    }

    // SystemUI calls the credential prompt the bouncer. OEMs may omit this field.
    static Boolean promptLine(String line) {
        String field = line.trim();
        for (String name : new String[]{"mBouncerShowing", "mIsBouncerShowing",
                "mBouncerFullyShown", "mPrimaryBouncerFullyShown", "mPrimaryBouncerIsOrWillBeShowing", "mBouncerIsOrWillBeShowing"}) {
            if (field.equals(name + "=true")) return true;
            if (field.equals(name + "=false")) return false;
        }
        return null;
    }

    private static Boolean promptVisible() {
        Process process = null;
        try {
            process = new ProcessBuilder("/system/bin/dumpsys", "-t", "1", "activity", "service",
                    "com.android.systemui/.SystemUIService", "KeyguardUpdateMonitor").start();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream()))) {
                Boolean found = null;
                String line;
                while ((line = reader.readLine()) != null) {
                    Boolean value = promptLine(line);
                    if (Boolean.TRUE.equals(value)) return true;
                    if (value != null) found = value;
                }
                return found;
            }
        } catch (java.io.IOException | SecurityException unavailable) {
            return null;
        } finally {
            if (process != null) process.destroy();
        }
    }

    static String decision(boolean locked, Boolean visible, int attempts) {
        if (!locked) return "unlocked";
        if (Boolean.TRUE.equals(visible)) return "ready";
        if (attempts == 0) return "swipe";
        if (visible == null) return "unknown";
        return "blocked";
    }

    private static String preparePrompt(boolean direct, boolean retry) throws Exception {
        if (!locked()) return "unlocked";
        Class<?> displays = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object manager = displays.getMethod("getInstance").invoke(null);
        Method read = displays.getMethod("getDisplayInfo", int.class);
        Object display = read.invoke(manager, 0);
        Boolean awake = interactive();
        if (Boolean.FALSE.equals(awake) || displayState(display) != android.view.Display.STATE_ON) {
            if (!locked()) return "unlocked";
            // Only toggle power when the device is still asleep. A second press
            // during a wake transition can put the screen back to sleep.
            if (direct) System.out.println("wake");
            int key = Boolean.FALSE.equals(awake) && Boolean.FALSE.equals(interactive())
                    ? KeyEvent.KEYCODE_POWER : KeyEvent.KEYCODE_WAKEUP;
            long downTime = SystemClock.uptimeMillis();
            dispatch(new KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, key, 0));
            SystemClock.sleep(65);
            dispatch(new KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, key, 0));
            long deadline = SystemClock.uptimeMillis() + 2500;
            do {
                SystemClock.sleep(80);
                if (!locked()) return "unlocked";
                display = read.invoke(manager, 0);
                awake = interactive();
                int state = displayState(display);
                if (!Boolean.FALSE.equals(awake) && (state == android.view.Display.STATE_ON
                        || state == android.view.Display.STATE_UNKNOWN)) break;
                if (SystemClock.uptimeMillis() >= deadline) return "timeout";
            } while (true);
            // Allow the keyguard animation to finish before sending touch events.
            SystemClock.sleep(direct ? 750 : 450);
            display = read.invoke(manager, 0);
        }
        if (!locked()) return "unlocked";
        if (!direct) return swipe(display, 0) ? "ready" : "unlocked";
        for (int attempts = 0; ; attempts++) {
            Boolean visible = promptVisible();
            String next = decision(locked(), visible, attempts);
            if (!next.equals("swipe") && !next.equals("retry")) return next;
            System.out.println(retry ? "retry" : next);
            if (!swipe(read.invoke(manager, 0), retry ? 2 : 1)) return "unlocked";
        }
    }

    private static boolean swipe(Object display, int attempt) throws Exception {
        int width = display.getClass().getField("logicalWidth").getInt(display);
        int height = display.getClass().getField("logicalHeight").getInt(display);
        if (width <= 0 || height <= 0) return false;

        long start = SystemClock.uptimeMillis();
        for (int step = 0; step <= 16; step++) {
            boolean active = locked();
            if (!active && step == 0) return false;
            int action = !active ? MotionEvent.ACTION_CANCEL : step == 0 ? MotionEvent.ACTION_DOWN
                    : step == 16 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                    width * (attempt == 2 ? .24f : .5f), height * ((attempt == 0 ? .82f : attempt == 2 ? .86f : .91f) - step * .04f), 0);
            event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            try { dispatch(event); } finally { event.recycle(); }
            if (!active) return false;
            if (step < 16) SystemClock.sleep(15);
        }
        SystemClock.sleep(attempt == 0 ? 350 : 600);
        return locked();
    }

    private static void run(boolean touchscreen, boolean direct) throws Exception {
        // app_process lacks ApplicationSharedMemory on newer Android versions.
        // Look up the window binder directly, retaining the keyguard check.
        Object binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "window");
        windows = Class.forName("android.view.IWindowManager$Stub")
                .getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
        if (windows == null) return;
        locked = Class.forName("android.view.IWindowManager").getMethod("isKeyguardLocked");
        Class<?> manager;
        try { manager = Class.forName("android.hardware.input.InputManagerGlobal"); }
        catch (ClassNotFoundException older) { manager = Class.forName("android.hardware.input.InputManager"); }
        input = manager.getMethod("getInstance").invoke(null);
        inject = manager.getMethod("injectInputEvent", InputEvent.class, int.class);
        if (touchscreen) { touch(); return; }
        boolean active = !direct;
        if (!direct) {
            if (!preparePrompt(false, false).equals("ready")) return;
            System.out.println("ready");
        }
        int key;
        while ((key = System.in.read()) >= 0) {
            if (direct && (key == 1 || key == 2)) {
                String result = preparePrompt(true, key == 2);
                active = result.equals("ready") || result.equals("unknown");
                System.out.println(result);
                continue;
            }
            if (!locked()) {
                active = false;
                System.out.println("unlocked");
                if (direct) continue;
                return;
            }
            // Status requests must never become keyboard events.
            if (key == 127) { System.out.println("locked"); continue; }
            if (!active) return;
            KeyEvent[] keys = events(key);
            if (keys == null || keys.length == 0 || !locked()) return;
            long now = SystemClock.uptimeMillis();
            for (KeyEvent event : keys) {
                KeyEvent fresh = new KeyEvent(now, now, event.getAction(), event.getKeyCode(), 0,
                        event.getMetaState(), KeyCharacterMap.VIRTUAL_KEYBOARD, event.getScanCode(), KeyEvent.FLAG_FROM_SYSTEM,
                        android.view.InputDevice.SOURCE_KEYBOARD);
                if (!Boolean.TRUE.equals(inject.invoke(input, fresh, 2))) return;
            }
            System.out.println("ok");

        }
    }

    public static void main(String[] args) {
        try {
            android.os.Looper.prepareMainLooper();
            if (args.length == 1 && (args[0].equals("screen.on") || args[0].equals("screen.off"))) {
                Method power = Class.forName("com.genymobile.scrcpy.device.Device")
                        .getMethod("setDisplayPower", int.class, boolean.class);
                if (Boolean.TRUE.equals(power.invoke(null, 0, args[0].equals("screen.on"))))
                    System.out.println("display-ok");
            } else if (args.length == 0) run(false, false);
            else if (args.length == 1 && args[0].equals("direct")) run(false, true);
            else if (args.length == 1 && args[0].equals("touch")) run(true, false);
        } catch (Exception unavailable) {
            // OEM restrictions, injection errors and disconnects all close the session.
        }
        System.exit(0);
    }
}
