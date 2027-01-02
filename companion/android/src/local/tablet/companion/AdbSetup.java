package local.tablet.companion;

import android.app.*;
import android.content.*;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** One connection form for listening, local relay and user-confirmed ADB configuration. */
final class AdbSetup {
    interface Start { void run(Intent intent); default boolean video() { return false; } }
    private final Activity activity;
    private final SharedPreferences prefs;
    private final boolean local;
    private final LinearLayout form;
    private final EditText host, port;
    private final RadioButton wireless;
    private final Button pair, qr, enable, disable;
    private final TextView hint, status;
    private final CheckBox duplicate;
    private final AlertDialog dialog;
    private boolean busy;

    AdbSetup(Activity a, String address, Start start) {
        this(a, address, 0, start);
    }

    AdbSetup(Activity a, String address, int discoveredPort, Start start) {
        this(a, address, discoveredPort, false, start);
    }

    AdbSetup(Activity a, String address, int discoveredPort, boolean tryLegacy, Start start) {
        boolean video = start != null && start.video();
        activity = a;
        local = address == null;
        prefs = a.getSharedPreferences("direct", Context.MODE_PRIVATE);
        SharingDevices.migrate(prefs);
        String prefix = local ? "local" : SharingDevices.key(address);
        boolean saved = local || SharingDevices.saved(prefs).contains(address);
        ScrollView scroll = new ScrollView(a);
        form = column();
        scroll.addView(form);
        if (!local) action("Find nearby", v -> discover(start));
        String suggestion = !local && address.isEmpty() ? localPrefix(a) : "";
        Button use = suggestion.isEmpty() ? null : button("Use " + suggestion, v -> applyPrefix(suggestion));
        host = local ? null : input(form, "Sharing device IPv4 address", InputType.TYPE_CLASS_PHONE, use);
        if (!local) host.setText(address);
        if (use != null) {
            host.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                public void onTextChanged(CharSequence s, int start, int before, int count) {}
                public void afterTextChanged(Editable s) {
                    use.setVisibility(s.length() == 0 ? View.VISIBLE : View.INVISIBLE);
                }
            });
        }
        EditText name = local ? null : input(form, "Device name (optional)", InputType.TYPE_CLASS_TEXT);
        if (!local) {
            name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(36)});
            name.setText(prefs.getString(prefix + "Name", ""));
        }
        label(form, "Connection");
        RadioGroup group = new RadioGroup(a);
        wireless = option(group, "Wireless debugging · encrypted");
        RadioButton legacy = option(group, "Legacy ADB · unencrypted");
        form.addView(group);
        hint = new TextView(a);
        form.addView(hint);
        LinearLayout pairing = new LinearLayout(a);
        form.addView(pairing);
        pair = button("Pair with code", v -> pairing());
        pair.setTag(AppDialog.PRIMARY);
        qr = local ? null : button("Pair with QR code", v -> qrPairing());
        boolean stack = a.getResources().getConfiguration().fontScale > 1.25f;
        pairing.setOrientation(stack ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        pairing.addView(pair, stack ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -1, 1));
        if (qr != null) {
            LinearLayout.LayoutParams size = stack ? new LinearLayout.LayoutParams(-1, -2)
                    : new LinearLayout.LayoutParams(0, -1, 1);
            if (!stack) size.setMarginStart(Math.round(6 * a.getResources().getDisplayMetrics().density));
            pairing.addView(qr, size);
        }
        port = input(form, "Connection port", InputType.TYPE_CLASS_NUMBER);
        action("Test connection", v -> testConnection());
        VideoPicker presets = video ? new VideoPicker(a, VideoMode.saved(prefs, prefix), null) : null;
        if (video) {
            LinearLayout heading = new LinearLayout(a);
            form.addView(heading);
            label(heading, "Video mode").setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            Help.question(a, heading, "videomode", new Palette(a, Palette.dark(a)).accent);
            form.addView(presets);
            CheckBox rtc = new CheckBox(a);
            rtc.setText("Try WebRTC · wireless debugging (ARM64)");
            rtc.setChecked(prefs.getBoolean("rtcVideo", false));
            rtc.setOnCheckedChangeListener((v, on) -> prefs.edit().putBoolean("rtcVideo", on).apply());
            form.addView(rtc);
            host.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                public void onTextChanged(CharSequence s, int start, int before, int count) {}
                public void afterTextChanged(Editable s) {
                    String ip = s.toString().trim();
                    try { LocalAdb.address(ip); } catch (IOException incomplete) { return; }
                    presets.select(VideoMode.saved(prefs, SharingDevices.key(ip)));
                }
            });
        }
        RadioGroup sources = new RadioGroup(a);
        RadioButton media = option(sources, "Media only");
        RadioButton both = option(sources, "ADB media + microphone");
        RadioButton mic = option(sources, "Microphone only · TCP");
        sources.check(media.getId());
        LinearLayout ticket = new LinearLayout(a);
        ticket.setOrientation(LinearLayout.VERTICAL);
        label(ticket, "On the sender, tap Share → ADB capture → Share microphone. Paste its one-time invite here.");
        EditText code = input(ticket, "Microphone invite", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if (a instanceof DirectAudioActivity && a.getPackageManager().hasSystemFeature("android.hardware.camera.any")) {
            Button scan = new Button(a);
            scan.setText("Scan microphone QR");
            scan.setAllCaps(false);
            scan.setOnClickListener(v -> ((DirectAudioActivity)a).scanMicrophone(code));
            ticket.addView(scan);
        }
        ticket.setVisibility(View.GONE);
        sources.setOnCheckedChangeListener((g, id) -> ticket.setVisibility(media.isChecked() ? View.GONE : View.VISIBLE));
        if (!local && !video) {
            label(form, "Audio source");
            form.addView(sources);
            form.addView(ticket);
        }
        RadioGroup codecs = new RadioGroup(a);
        if (!local && !video) label(form, "Audio codec");
        RadioButton opus = option(codecs, "Opus · 192 kbps solo · 128 kbps dual");
        option(codecs, "PCM · Lossless");
        codecs.check(opus.getId());
        if (!local && !video) form.addView(codecs);
        duplicate = new CheckBox(a);
        duplicate.setText("Keep sharing device speakers on (Android 13+)");
        if (!local && !video) {
            form.addView(duplicate);
            TextView warning = new TextView(a);
            warning.setText("Some apps restrict audio duplication. If sound is missing, turn this option off.");
            warning.setVisibility(View.GONE);
            duplicate.setOnCheckedChangeListener((v, on) -> warning.setVisibility(on ? View.VISIBLE : View.GONE));
            form.addView(warning);
        }
        label(form, "Advanced");
        if (!local) action("Manage legacy ADB", this::toggleLegacy);
        enable = action("Enable legacy port 5555", v -> confirm(true));
        disable = action("Disable legacy ADB", v -> confirm(false));
        if (!local) {
            enable.setVisibility(View.GONE);
            disable.setVisibility(View.GONE);
        }
        status = new TextView(a);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        form.addView(status);
        group.setOnCheckedChangeListener((g, id) -> {
            boolean tls = wireless.isChecked();
            hint.setText(tls
                    ? "Pair once in Wireless debugging. To connect, use the port beside IP address & port. The pairing port is temporary."
                    : "Use a trusted private network only. Approve only your own devices. The usual legacy port is 5555.");
            pairing.setVisibility(tls ? View.VISIBLE : View.GONE);
            port.setHint(tls ? "Wireless connection port" : "Current legacy port");
            int remembered = saved ? prefs.getInt(prefix + (tls ? "TlsPort" : "LegacyPort"), 0) : 0;
            if (tls && discoveredPort > 0) remembered = discoveredPort;
            port.setText(remembered > 0 ? Integer.toString(remembered) : tls ? "" : "5555");
            status.setText("");
        });
        // Preserve the route of existing saved addresses. A new endpoint starts encrypted.
        boolean old = saved && (!local || prefs.contains("localWireless"));
        group.check((!tryLegacy && (discoveredPort > 0 || !old || prefs.getBoolean(prefix + "Wireless", false)) ? wireless : legacy).getId());
        if (tryLegacy) {
            port.setText(Integer.toString(discoveredPort < 0 ? -discoveredPort : 5555));
            status.setText(discoveredPort < 0 ? "Advertised legacy port. Verify before connecting." : "Port 5555 is reachable. Test connection to verify ADB authorization.");
        }
        AlertDialog.Builder builder = new AppDialog(a)
                .setTitle(local ? "ADB on this sharing device" : video ? "Advanced direct video" : "Connect to sharing device")
                .setView(scroll).setNegativeButton("Close", null);
        builder.setPositiveButton(local ? "Save port" : video ? "Show preview" : "Listen", null);
        if (saved && !local) builder.setNeutralButton("Forget", null);
        dialog = builder.show();
        if (!local && saved && wireless.isChecked() && discoveredPort == 0) detect(address, dialog, port, false);
        if (saved && !local) dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(v -> {
            if (busy) return;
            new AppDialog(a).setTitle("Forget " + address + "?")
                    .setMessage("Remove this saved address and name. Wireless debugging pairing stays in place.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Forget", (d,i) -> {
                        SharingDevices.forget(prefs, address);
                        dialog.dismiss();
                    }).show();
        });
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (busy) return;
            String target = mic.isChecked() ? null : address();
            String invitation = code.getText().toString().trim();
            if (!local && !video && !media.isChecked()) {
                try {
                    AudioInvite parsed = new AudioInvite(invitation);
                    if (parsed.bridge || parsed.minutes != 0 || !MirrorPreview.remote(parsed.address.getHostAddress()))
                        throw new IOException();
                    if (both.isChecked() && !parsed.address.equals(LocalAdb.address(target))) throw new IOException();
                } catch (IOException e) {
                    code.setError("Use a fresh microphone invite from the selected device.");
                    return;
                }
                if (mic.isChecked()) {
                    dialog.dismiss();
                    start.run(new Intent(a, DirectAudioService.class).setAction("receive").putExtra("micInvite", invitation));
                    return;
                }
            }
            int number = connectionPort(target);
            if (number < 0) return;
            boolean secure = wireless.isChecked();
            if (video) {
                try {
                    if (!MirrorPreview.remote(target)) { host.setError("Choose another device."); return; }
                } catch (IOException | SecurityException error) { host.setError("Check the device address."); return; }
            }
            String dest = local ? prefix : SharingDevices.key(target);
            SharedPreferences.Editor edit = prefs.edit().putBoolean(dest + "Wireless", secure)
                    .putInt(dest + (secure ? "TlsPort" : "LegacyPort"), number);
            if (video) edit.putString(dest + "VideoMode", presets.mode.name());
            if (!local) {
                java.util.Set<String> addresses = SharingDevices.saved(prefs);
                addresses.add(target);
                edit.putStringSet("sharingDevices", addresses).putString(video ? "lastVideo" : "lastTv", target)
                        .putString(dest + "Name", name.getText().toString().trim());
            }
            edit.apply();
            dialog.dismiss();
            if (!local && start != null) start.run((video ? new Intent() : new Intent(a, DirectAudioService.class).setAction("receive"))
                    .putExtra("micInvite", both.isChecked() ? invitation : null)
                    .putExtra("tvAddress", target).putExtra("adbPort", number).putExtra("adbWireless", secure)
                    .putExtra("adbOpus", opus.isChecked()).putExtra("tvSpeakers", duplicate.isChecked()));
        });
    }

    private void toggleLegacy(View v) {
        boolean open = enable.getVisibility() == View.VISIBLE;
        enable.setVisibility(open ? View.GONE : View.VISIBLE);
        disable.setVisibility(open ? View.GONE : View.VISIBLE);
        ((Button)v).setText(open ? "Manage legacy ADB" : "Hide legacy controls");
    }

    private void discover(Start start) {
        if (busy) return;
        new SharingDevices.Scan(activity, (ip, number, legacy) -> {
            dialog.dismiss();
            new AdbSetup(activity, ip, number, legacy, start);
        }).start();
    }

    private TextView label(LinearLayout parent, String title) {
        TextView text = new TextView(activity);
        text.setText(title);
        text.setTextSize(15);
        text.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        text.setPadding(0, Math.round(14 * activity.getResources().getDisplayMetrics().density), 0, 0);
        parent.addView(text);
        return text;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * activity.getResources().getDisplayMetrics().density);
        layout.setPadding(pad, 0, pad, pad / 2);
        return layout;
    }

    private EditText input(LinearLayout parent, String label, int type) {
        return input(parent, label, type, null);
    }

    private void applyPrefix(String suggestion) {
        if (host.length() != 0) return;
        host.setText(suggestion);
        host.requestFocus();
        host.setSelection(suggestion.length());
        activity.getSystemService(android.view.inputmethod.InputMethodManager.class)
                .showSoftInput(host, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
    }

    private EditText input(LinearLayout parent, String label, int type, Button accessory) {
        EditText field = new EditText(activity);
        field.setId(View.generateViewId());
        if (accessory == null) label(parent, label).setLabelFor(field.getId());
        else {
            LinearLayout row = new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            parent.addView(row);
            TextView title = label(row, "Device IP");
            title.setPadding(0, 0, 0, 0);
            title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            title.setLabelFor(field.getId());
            accessory.setTextSize(13);
            row.addView(accessory, new LinearLayout.LayoutParams(-2, -2));
        }
        if (label.contains("IPv4")) field.setHint("192.168.1.10");
        field.setContentDescription(label);
        field.setSingleLine(true);
        field.setInputType(type);
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        parent.addView(field);
        return field;
    }

    private RadioButton option(RadioGroup group, String label) {
        RadioButton button = new RadioButton(activity);
        button.setId(View.generateViewId());
        button.setText(label);
        group.addView(button);
        return button;
    }

    private Button action(String label, View.OnClickListener listener) {
        Button b = button(label, listener);
        form.addView(b);
        return b;
    }

    private Button button(String label, View.OnClickListener listener) {
        Button b = new Button(activity);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(listener);
        return b;
    }

    static String prefix(java.net.InetAddress ip, int bits) {
        if (!(ip instanceof java.net.Inet4Address) || !ip.isSiteLocalAddress() || bits < 8 || bits >= 32) return "";
        StringBuilder text = new StringBuilder();
        byte[] bytes = ip.getAddress();
        for (int i = 0; i < bits / 8; i++) text.append(bytes[i] & 255).append('.');
        return text.toString();
    }

    private static String localPrefix(Context context) {
        try {
            android.net.ConnectivityManager cm = context.getSystemService(android.net.ConnectivityManager.class);
            for (android.net.Network network : cm.getAllNetworks()) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps == null || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        || !(caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                        || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))) continue;
                android.net.LinkProperties links = cm.getLinkProperties(network);
                if (links == null) continue;
                for (android.net.LinkAddress link : links.getLinkAddresses()) {
                    String result = prefix(link.getAddress(), link.getPrefixLength());
                    if (!result.isEmpty()) return result;
                }
            }
        } catch (RuntimeException unavailable) { /* Manual entry still works. */ }
        return "";
    }

    private String address() {
        if (local) return null;
        String ip = host.getText().toString().trim();
        try { LocalAdb.address(ip); return ip; }
        catch (IOException e) { host.setError(e.getMessage()); host.requestFocus(); return ""; }
    }

    private int connectionPort(String target) {
        if ("".equals(target)) return -1;
        if (wireless.isChecked() && !WirelessAdb.paired(activity, local ? "127.0.0.1" : target)) {
            status.setText("Pair with code first.");
            pair.requestFocus();
            return -1;
        }
        try { return WirelessAdb.port(port.getText().toString()); }
        catch (IOException e) { port.setError(e.getMessage()); port.requestFocus(); return -1; }
    }

    private void update(boolean working, String message) {
        busy = working;
        for (View v : new View[]{pair, qr, enable, disable, host, port, dialog.getButton(DialogInterface.BUTTON_POSITIVE)})
            if (v != null) v.setEnabled(!working);
        RadioGroup group = (RadioGroup)wireless.getParent();
        for (int i = 0; i < group.getChildCount(); i++) group.getChildAt(i).setEnabled(!working);
        status.setText(message);
        status.post(() -> status.requestRectangleOnScreen(new android.graphics.Rect(0,0,status.getWidth(),status.getHeight())));
    }

    private void detect(String ip, AlertDialog window, EditText field, boolean pairing) {
        String initial = field.getText().toString();
        SharingDevices.Search search = new SharingDevices.Search(activity, (type, address, number) -> {
            if (!window.isShowing() || busy || !wireless.isChecked() || !address.equals(ip)
                    || !address.equals(host.getText().toString().trim()) || !initial.contentEquals(field.getText())) return;
            field.setText(Integer.toString(number));
            field.setError(null);
            status.setText(pairing ? "Pairing port detected." : "Connection port detected.");
        });
        window.setOnDismissListener(d -> search.stop());
        search.ui.postDelayed(search::stop, pairing ? 60000 : 6000);
        search.watch(pairing ? SharingDevices.PAIR : SharingDevices.CONNECT);
    }

    static String qrPayload(String service, String password) {
        return "WIFI:T:ADB;S:" + service + ";P:" + password + ";;";
    }

    private void qrPairing() {
        String target = address();
        if (target.isEmpty() || busy) return;
        String service = "studio-" + java.util.UUID.randomUUID().toString().substring(0, 12);
        String password = java.util.UUID.randomUUID().toString().replace("-", "");
        ImageView image = new ImageView(activity);
        image.setAdjustViewBounds(true);
        image.setMaxHeight(Math.round(300 * activity.getResources().getDisplayMetrics().density));
        image.setImageBitmap(ScanActivity.renderCode(qrPayload(service, password)));
        AlertDialog prompt = new AppDialog(activity).setTitle("Pair with QR code")
                .setMessage("On " + target + ", open Wireless debugging → Pair device with QR code. Scan within two minutes. This grants debugging access. Use code pairing if discovery is blocked.")
                .setView(image).setNegativeButton("Cancel", null).create();
        prompt.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        SharingDevices.Search search = new SharingDevices.Search(activity, (type, ip, number) -> {
            if (!target.equals(ip) || !prompt.isShowing() || !dialog.isShowing() || busy) return;
            prompt.dismiss();
            update(true, "Pairing…");
            new Thread(() -> {
                String result = pair(activity, ip, number, password.getBytes(StandardCharsets.US_ASCII));
                activity.runOnUiThread(() -> {
                    if (!dialog.isShowing()) return;
                    update(false, result);
                    if (result.startsWith("Paired.")) detect(ip, dialog, port, false);
                });
            }, "adb-qr-pair").start();
        });
        prompt.setOnDismissListener(ignored -> search.stop());
        prompt.show();
        search.watch(SharingDevices.PAIR, service);
        search.ui.postDelayed(() -> {
            if (!prompt.isShowing()) return;
            prompt.dismiss();
            status.setText("QR expired. Try again or pair with code.");
        }, 120000);
    }

    private void pairing() {
        String target = address();
        if ("".equals(target)) return;
        LinearLayout fields = column();
        EditText pairing = input(fields, "Temporary pairing port", InputType.TYPE_CLASS_NUMBER);
        EditText code = input(fields, "Six-digit pairing code", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        code.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        AlertDialog.Builder builder = new AppDialog(activity).setTitle("Pair with sharing device")
                .setMessage("Open Wireless debugging → Pair device with pairing code on the sharing device. Keep it open. Pairing grants broad debugging access."
                        + (local ? " Use split screen or reply by notification while Settings stays open." : ""))
                .setView(fields).setPositiveButton("Pair", null).setNegativeButton("Cancel", null);
        if (local) builder.setNeutralButton("Use notification", (d, i) -> PairReply.prepare(activity, status));
        AlertDialog prompt = builder.create();
        prompt.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        prompt.show();
        if (!local) detect(target, prompt, pairing, true);
        prompt.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            int number;
            try { number = WirelessAdb.port(pairing.getText().toString()); }
            catch (IOException invalid) { pairing.setError(invalid.getMessage()); return; }
            String digits = code.getText().toString();
            if (!WirelessAdb.validCode(digits)) { code.setError("Enter all six digits."); return; }
            byte[] secret = digits.getBytes(StandardCharsets.US_ASCII);
            code.getText().clear();
            prompt.dismiss();
            update(true, "Pairing…");
            new Thread(() -> {
                String result = pair(activity, target, number, secret);
                activity.runOnUiThread(() -> {
                    update(false, result);
                    if (!local && dialog.isShowing() && result.startsWith("Paired.")) detect(target, dialog, port, false);
                });
            }, "adb-pair").start();
        });
    }

    static String pair(Context context, String target, int number, byte[] secret) {
        try {
            WirelessAdb.pair(context, LocalAdb.target(target), number, secret);
            AppLog.event(context, "ADB paired");
            return "Paired. Enter the connection port from Wireless debugging.";
        } catch (Exception | LinkageError failure) {
            AppLog.event(context, "ADB setup failure " + failure.getClass().getSimpleName());
            return "Pairing failed. Check the pairing port and get a fresh code."
                    + (target == null ? " If local access is blocked, pair from the listening device." : "");
        } finally { java.util.Arrays.fill(secret, (byte)0); }
    }

    static String failureMessage(Throwable error, boolean secure) {
        if (secure && error instanceof javax.net.ssl.SSLException) return WirelessAdb.classify(error).message;
        if ("ADB authorization failed".equals(error.getMessage())
                || "Authorization needed".equals(error.getMessage()))
            return secure ? "ADB authorization failed. Verify the sharing device and pair again."
                    : "ADB authorization failed. Unlock the sharing device and approve the connection.";
        if ("Sharing device audio unavailable".equals(error.getMessage()) || "Upload failed".equals(error.getMessage()))
            return "ADB connected but capture could not start. Unlock the sharing device and check Android 11+ support.";
        String reason = ShareNetwork.reason(error);
        if (reason.equals("connection refused")) return secure
                ? "Connection refused. Check IP address & port on the Wireless debugging screen."
                : "Connection refused. Check the legacy ADB port.";
        if (reason.endsWith("unreachable")) return "Device unreachable. Check the address and network.";
        if (reason.equals("timeout")) return "Connection timed out. Check the address and device port.";
        return secure ? "Cannot connect. Check Wi-Fi and the Wireless debugging connection port or use Find nearby."
                : "Cannot connect. Check the address and legacy port, then approve debugging on the sharing device.";
    }

    private void testConnection() {
        if (busy) return;
        String target = address();
        int number = connectionPort(target);
        if (number < 0) return;
        boolean secure = wireless.isChecked();
        update(true, "Checking ADB authorization…");
        new Thread(() -> {
            String result;
            try (java.net.Socket socket = new java.net.Socket();
                 com.tananaev.adblib.AdbConnection adb = LocalAdb.connect(activity, target, socket, number, secure)) {
                result = "ADB connected on port " + number + ". No audio started.";
            } catch (Exception | LinkageError failure) {
                AppLog.event(activity, "ADB connection failure " + failure.getClass().getSimpleName());
                result = failureMessage(failure, secure);
            }
            String message = result;
            activity.runOnUiThread(() -> update(false, message));
        }, "adb-check").start();
    }

    private void confirm(boolean on) {
        String target = address();
        int number = connectionPort(target);
        if (number < 0) return;
        boolean secure = wireless.isChecked();
        if (on && !secure && number == 5555) {
            update(false, "Port 5555 is already selected. If closed, use Wireless debugging or an authorized USB connection.");
            return;
        }
        new AppDialog(activity)
                .setTitle((on ? "Enable legacy ADB on " : "Disable legacy ADB on ") + (local ? "this device" : target) + "?")
                .setMessage((on ? "Port 5555 exposes unencrypted debugging on your network until disabled. Use only a trusted private network. Disable it when finished."
                        : "Return legacy ADB to USB. Wireless debugging is controlled separately in Settings.")
                        + " Restarting ADB may disconnect active sessions. Approve the system prompt if shown.")
                .setPositiveButton(on ? "Enable 5555" : "Disable", (d, i) -> change(target, number, secure, on))
                .setNegativeButton("Cancel", null).show();
    }

    private void change(String target, int number, boolean secure, boolean on) {
        update(true, "Waiting for the sharing device…");
        new Thread(() -> {
            boolean replied = false;
            try {
                LocalAdb.configure(activity, target, number, secure, on);
                replied = true;
            } catch (Exception | LinkageError failure) { /* Restart can close the socket. */ }
            try { Thread.sleep(1800); } catch (InterruptedException stopped) { return; }
            boolean open = LocalAdb.available(activity, target);
            String result = (replied ? "Request sent. " : "Change unconfirmed. ")
                    + (open ? "Port 5555 is reachable. Select Legacy ADB to use it." : "Port 5555 is unreachable. Verify in Developer options.")
                    + (secure ? " Wireless debugging may need a new port or pairing." : "");
            activity.runOnUiThread(() -> update(false, result));
        }, "adb-mode").start();
    }
}
