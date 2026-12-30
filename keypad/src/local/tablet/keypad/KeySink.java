package local.tablet.keypad;

import android.os.SystemClock;
import android.view.InputEvent;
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

    private static void run() throws Exception {
        windows = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null);
        locked = Class.forName("android.view.IWindowManager").getMethod("isKeyguardLocked");
        Class<?> manager;
        try { manager = Class.forName("android.hardware.input.InputManagerGlobal"); }
        catch (ClassNotFoundException older) { manager = Class.forName("android.hardware.input.InputManager"); }
        input = manager.getMethod("getInstance").invoke(null);
        inject = manager.getMethod("injectInputEvent", InputEvent.class, int.class);
        if (!locked()) return;
        System.out.println("ready");
        int key;
        while ((key = System.in.read()) >= 0) {
            KeyEvent[] keys = events(key);
            if (keys == null || keys.length == 0 || !locked()) return;
            long now = SystemClock.uptimeMillis();
            for (KeyEvent event : keys) {
                KeyEvent fresh = new KeyEvent(now, now, event.getAction(), event.getKeyCode(), 0,
                        event.getMetaState(), KeyCharacterMap.VIRTUAL_KEYBOARD, 0);
                if (!Boolean.TRUE.equals(inject.invoke(input, fresh, 2))) return;
            }
            System.out.println("ok");
            if (key == 13) return;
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
            } else if (args.length == 0) run();
        } catch (Exception unavailable) {
            // OEM restrictions, injection errors and disconnects all close the session.
        }
        System.exit(0);
    }
}
