package local.tablet.companion;

import static org.junit.Assert.*;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.*;
import org.robolectric.shadows.*;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.view.*;
import android.widget.*;
import java.util.ArrayList;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = {29, 30, 34, 35})
public class UnifiedTest {
    @Test public void wirelessIdentitySurvivesReload() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        byte[] first = LocalAdb.identity(c).getAdbPublicKeyPayload();
        assertArrayEquals(first, LocalAdb.identity(c).getAdbPublicKeyPayload());
        String host = "192.168.8.180";
        c.getSharedPreferences("wirelessAdb", 0).edit().putString(host, "test-pin").commit();
        assertTrue(WirelessAdb.pinned(c, host));
        assertTrue(WirelessAdb.paired(c, host));
    }

    @Test public void tlsFailuresDoNotAllSuggestRepairing() {
        javax.net.ssl.SSLHandshakeException error = new javax.net.ssl.SSLHandshakeException("connection reset");
        assertEquals(WirelessAdb.Failure.INTERRUPTED, WirelessAdb.classify(error));
        assertFalse(AdbSetup.failureMessage(error,true).contains("pair again"));
        error.initCause(new WirelessAdb.ChangedKey());
        assertEquals(WirelessAdb.Failure.CHANGED, WirelessAdb.classify(error));
        assertTrue(AdbSetup.failureMessage(error,true).contains("identity changed"));
        assertEquals(WirelessAdb.Failure.REJECTED, WirelessAdb.classify(
                new javax.net.ssl.SSLHandshakeException("TLSV1_ALERT_UNKNOWN_CA: alert unknown ca")));
        assertEquals(WirelessAdb.Failure.CERTIFICATE, WirelessAdb.classify(new java.security.cert.CertificateException()));
        assertEquals(WirelessAdb.Failure.OTHER, WirelessAdb.classify(new javax.net.ssl.SSLHandshakeException("unknown")));
    }
    @Test public void syncBatchesPreserveFileAndPacketLimits() throws Exception {
        byte[] file = new byte[733930];
        new java.util.Random(80).nextBytes(file);
        for (int limit : new int[]{4096, 65536, 1048576}) {
            java.io.ByteArrayOutputStream wire = new java.io.ByteArrayOutputStream();
            int writes = LocalAdb.sendFile(new java.io.ByteArrayInputStream(file) {
                @Override public int read(byte[] b, int off, int len) {
                    return super.read(b, off, Math.min(997, len));
                }
            }, "/data/local/tmp/test.jar", limit, 123, packet -> {
                assertTrue(packet.length <= limit);
                wire.write(packet);
            });
            if (limit == 1048576) assertEquals(1, writes);
            java.nio.ByteBuffer data = java.nio.ByteBuffer.wrap(wire.toByteArray()).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            java.io.ByteArrayOutputStream result = new java.io.ByteArrayOutputStream();
            byte[] tag = new byte[4];
            data.get(tag);
            assertEquals("SEND", new String(tag, "US-ASCII"));
            byte[] name = new byte[data.getInt()];
            data.get(name);
            assertEquals("/data/local/tmp/test.jar,33152", new String(name, "US-ASCII"));
            while (true) {
                data.get(tag);
                String kind = new String(tag, "US-ASCII");
                int length = data.getInt();
                if (kind.equals("DONE")) { assertEquals(123, length); break; }
                assertEquals("DATA", kind);
                assertTrue(length > 0 && length <= 65536);
                byte[] chunk = new byte[length];
                data.get(chunk);
                result.write(chunk);
            }
            assertFalse(data.hasRemaining());
            assertArrayEquals(file, result.toByteArray());
        }
    }

    @Test public void outgoingConnectionsUseAndroidRouting() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        for (String host : new String[]{"192.168.8.180", "100.85.5.8", "127.0.0.1"}) {
            java.net.InetAddress address = java.net.InetAddress.getByName(host);
            class TestSocket extends java.net.Socket {
                int calls;
                @Override public void connect(java.net.SocketAddress remote, int timeout) {
                    assertEquals(new java.net.InetSocketAddress(address, 45603), remote);
                    assertEquals(5000, timeout);
                    calls++;
                }
            }
            try (TestSocket socket = new TestSocket()) {
                ShareNetwork.connect(context, socket, address, 45603, 5000);
                assertEquals(1, socket.calls);
            }
        }
    }

    @Test public void handoffRetriesAreBoundedAndLogsOmitRawMessages() {
        java.net.ConnectException refused = new java.net.ConnectException("ECONNREFUSED sensitive data");
        assertEquals("connection refused", ShareNetwork.reason(refused));
        assertEquals("timeout", ShareNetwork.reason(new java.net.SocketTimeoutException()));
        assertEquals("host unreachable", ShareNetwork.reason(new java.net.NoRouteToHostException()));
        assertEquals("network unreachable", ShareNetwork.reason(new java.net.ConnectException("ENETUNREACH")));
        assertEquals("ADB authorization required", ShareNetwork.reason(new java.io.IOException("Authorization needed")));
        assertTrue(DirectVideo.retry(refused, 0, true));
        assertFalse(DirectVideo.retry(refused, 0, false));
        assertFalse(DirectVideo.retry(refused, 3, true));
        assertFalse(DirectVideo.retry(new javax.net.ssl.SSLHandshakeException("bad certificate"), 0, true));
        assertFalse(DirectVideo.retry(new java.io.IOException("Pair first"), 0, true));
    }
    @Test public void listeningRecoveryRespectsStopAndPause() throws Exception {
        for (String action : new String[]{"stop", "paused", "disabled", "unexpected"}) {
            DirectAudioService service = Robolectric.buildService(DirectAudioService.class).create().get();
            service.getSharedPreferences("direct", 0).edit().putBoolean("recover", !action.equals("disabled"))
                    .putBoolean("pauseStop", false).apply();
            ListeningRecovery.clear(service);
            java.lang.reflect.Field field = DirectAudioService.class.getDeclaredField("slots");
            field.setAccessible(true);
            DirectAudioService.Peer[] slots = (DirectAudioService.Peer[]) field.get(service);
            for (int i = 0; i < 2; i++) {
                DirectAudioService.Peer peer = slots[i] = new DirectAudioService.Peer(i, true, false);
                peer.connected = true;
                peer.mix = new DirectAudioService.Mix();
                peer.mix.level = 35 + i;
                peer.mix.muted = i == 1;
                peer.retry = new Intent().putExtra("tvAddress", "192.0.2." + (i + 1))
                        .putExtra("adbWireless", true).putExtra("adbPort", 40000 + i)
                        .putExtra("adbOpus", true).putExtra("invite", "never-save");
            }
            DirectAudioService.active = DirectAudioService.receiving = true;
            DirectAudioService.ready = DirectAudioService.reconnectable = 3;
            DirectAudioService.paused = action.equals("paused");
            ListeningRecovery.save(service, slots);
            if (action.equals("stop")) service.onStartCommand(new Intent("stop"), 0, 1);
            service.onDestroy();
            Intent restart = Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService();
            Intent[] restored = ListeningRecovery.take(service);
            if (!action.equals("unexpected")) {
                assertNull(restart);
                assertEquals(0, restored.length);
                continue;
            }
            assertEquals(ListeningRecovery.RESTORE, restart.getAction());
            assertEquals(2, restored.length);
            assertEquals("192.0.2.1", restored[0].getStringExtra("tvAddress"));
            assertEquals(40001, restored[1].getIntExtra("adbPort", 0));
            assertTrue(restored[1].getBooleanExtra("adbWireless", false));
            assertTrue(restored[1].getBooleanExtra("restoreMute", false));
            assertEquals(35, restored[0].getIntExtra("restoreLevel", 0));
            assertFalse(restored[0].hasExtra("invite"));
            ListeningRecovery.save(service, slots);
            assertEquals(0, ListeningRecovery.take(service).length);
        }
    }

    @Test public void opusRatesFollowConfirmedSources() throws Exception {
        assertEquals(192000, LocalAdb.opusBitrate(false));
        assertEquals(128000, LocalAdb.opusBitrate(true));
        DirectAudioService service = Robolectric.buildService(DirectAudioService.class).create().get();
        java.lang.reflect.Field field = DirectAudioService.class.getDeclaredField("slots");
        field.setAccessible(true);
        DirectAudioService.Peer[] slots = (DirectAudioService.Peer[]) field.get(service);
        java.lang.reflect.Method adjust = DirectAudioService.class.getDeclaredMethod("adjustOpusRates");
        adjust.setAccessible(true);
        DirectAudioService.receiving = true;
        try {
            for (int i = 0; i < 2; i++) {
                slots[i] = new DirectAudioService.Peer(i, true, false);
                slots[i].mix = new DirectAudioService.Mix();
                slots[i].mix.health = "Steady · 125 ms local delay";
                slots[i].mix.counters = "Underruns 0";
                slots[i].opus = true;
                slots[i].retry = new Intent();
                slots[i].opusBitrate = LocalAdb.opusBitrate(i == 1);
            }
            slots[0].connected = true;
            adjust.invoke(service);
            assertFalse(slots[0].closed);
            slots[1].connected = true;
            adjust.invoke(service);
            assertTrue(slots[0].closed);
            assertEquals("Buffering…", slots[0].mix.health);
            assertEquals("", slots[0].mix.counters);
            assertEquals("Underruns 0", slots[1].mix.counters);
            assertFalse(slots[1].closed);
            adjust.invoke(service);
            assertFalse(slots[1].closed);
            slots[0] = null;
            slots[1].opus = false;
            adjust.invoke(service);
            assertFalse(slots[1].closed);
            slots[1].opus = true;
            adjust.invoke(service);
            assertTrue(slots[1].closed);
        } finally {
            slots[0] = slots[1] = null;
            service.onDestroy();
        }
    }

    @Test public void paletteFollowsPlatformAndPreservesExplicitThemes() {
        Context c = RuntimeEnvironment.getApplication();
        assertEquals(android.os.Build.VERSION.SDK_INT >= 31, Palette.dynamic(c));
        RuntimeEnvironment.setQualifiers("+night");
        assertTrue(Palette.dark(c));
        assertEquals(0xff0e1621, new Palette(c, true).page);
        assertEquals("Theme · Follow system", Palette.label(c));
        SharedPreferences appearance = c.getSharedPreferences("appearance", 0);
        appearance.edit().putInt("theme", 2).apply();
        assertEquals(0xff000000, new Palette(c, true).page);
        Palette amoled = new Palette(c, true);
        assertEquals(0xff121212, amoled.card);
        assertEquals(0xffffffff, amoled.ink);
        assertEquals(0xffffffff, amoled.muted);
        assertEquals(0xffffffff, amoled.accent);
        assertEquals(0xff000000, amoled.onAccent);
        assertNotEquals(0xff000000, new Palette(c, false).page);
        c.getSharedPreferences("appearance", 0).edit().putBoolean("dynamic", false).apply();
        assertEquals("Theme · cpyshare Blue", Palette.label(c));
        assertFalse(Palette.dynamic(c));
        assertEquals(0xff0e1621, new Palette(c, true).page);
        assertEquals(0xff9ecbff, new Palette(c, true).accent);
        assertEquals(0xff135ea8, new Palette(c, false).accent);
    }

    @Test public void addressSuggestionDoesNotMoveOrReplaceManualInput() throws Exception {
        try (var screen = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = screen.get();
            ConnectivityManager manager = activity.getSystemService(ConnectivityManager.class);
            ShadowConnectivityManager cm = Shadows.shadowOf(manager);
            Network network = manager.getActiveNetwork();
            NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
            Shadows.shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET);
            Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
            cm.setNetworkCapabilities(network, caps);
            LinkProperties links = new LinkProperties();
            links.setLinkAddresses(java.util.Collections.singletonList(LinkAddress.class
                    .getConstructor(java.net.InetAddress.class, int.class)
                    .newInstance(java.net.InetAddress.getByName("192.168.8.2"), 24)));
            cm.setLinkProperties(network, links);
            new AdbSetup(activity, "", intent -> {});
            var dialog = ShadowAlertDialog.getLatestAlertDialog();
            View root = dialog.getWindow().getDecorView();
            View chip = find(root, "Use 192.168.8.");
            assertNotNull(chip);
            LinearLayout header = (LinearLayout)chip.getParent();
            LinearLayout form = (LinearLayout)header.getParent();
            EditText host = (EditText)form.getChildAt(form.indexOfChild(header) + 1);
            assertEquals("", host.getText().toString());
            int width = Math.round(280 * activity.getResources().getDisplayMetrics().density);
            int spec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY);
            form.measure(spec, 0);
            form.layout(0, 0, width, form.getMeasuredHeight());
            int top = host.getTop();
            host.setText("10.4.3.2");
            assertEquals(View.INVISIBLE, chip.getVisibility());
            chip.performClick();
            assertEquals("10.4.3.2", host.getText().toString());
            form.measure(spec, 0);
            form.layout(0, 0, width, form.getMeasuredHeight());
            assertEquals(top, host.getTop());
            host.setText("");
            chip.performClick();
            assertEquals("192.168.8.", host.getText().toString());
            assertEquals(host.length(), host.getSelectionStart());
            View pair = find(root, "Pair with code"), qr = find(root, "Pair with QR code");
            assertSame(pair.getParent(), qr.getParent());
            assertTrue(qr.getLeft() > pair.getRight());
            dialog.dismiss();
        }
    }

    @Test public void inviteUsesWifiBehindVpn() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        ConnectivityManager manager = c.getSystemService(ConnectivityManager.class);
        ShadowConnectivityManager cm = Shadows.shadowOf(manager);
        Network vpn = manager.getActiveNetwork();
        NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
        Shadows.shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
        Shadows.shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN);
        cm.setNetworkCapabilities(vpn, caps);
        LinkProperties links = new LinkProperties();
        links.setLinkAddresses(java.util.Collections.singletonList(LinkAddress.class.getConstructor(java.net.InetAddress.class, int.class).newInstance(java.net.InetAddress.getByName("10.0.0.2"), 24)));
        cm.setLinkProperties(vpn, links);
        Network wifi = ShadowNetwork.newInstance(42);
        cm.addNetwork(wifi, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_WIFI, 0, true, true));
        NetworkCapabilities lan = ShadowNetworkCapabilities.newInstance();
        Shadows.shadowOf(lan).addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
        cm.setNetworkCapabilities(wifi, lan);
        LinkProperties local = new LinkProperties();
        local.setLinkAddresses(java.util.Collections.singletonList(LinkAddress.class.getConstructor(java.net.InetAddress.class, int.class).newInstance(java.net.InetAddress.getByName("192.168.1.3"), 24)));
        cm.setLinkProperties(wifi, local);
        assertEquals("192.168.1.3", DirectAudioService.localAddress(c).getHostAddress());
        c.getSharedPreferences("direct", 0).edit().putInt(ShareNetwork.KEY, ShareNetwork.VPN).apply();
        assertEquals("10.0.0.2", DirectAudioService.localAddress(c).getHostAddress());
    }

    @Test public void cellularSharingRequiresAnActualTunnel() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        ConnectivityManager manager = c.getSystemService(ConnectivityManager.class);
        ShadowConnectivityManager cm = Shadows.shadowOf(manager);
        Network network = manager.getActiveNetwork();
        NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
        Shadows.shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR);
        cm.setNetworkCapabilities(network, caps);
        LinkProperties links = new LinkProperties();
        java.net.InetAddress address = LocalAdb.address("100.87.3.8");
        links.setLinkAddresses(java.util.Collections.singletonList(LinkAddress.class
                .getConstructor(java.net.InetAddress.class, int.class).newInstance(address, 32)));
        cm.setLinkProperties(network, links);
        try { DirectAudioService.localAddress(c); fail("Carrier IP accepted"); }
        catch (java.net.NoRouteToHostException expected) {}
        Shadows.shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN);
        cm.setNetworkCapabilities(network, caps);
        assertEquals(address, DirectAudioService.localAddress(c));
        try { new ShareNetwork(c).select(ShareNetwork.LAN, null); fail("VPN accepted as Wi-Fi"); }
        catch (java.net.NoRouteToHostException expected) {}
        for (String bad : new String[]{"100.63.255.255","100.128.0.1","8.8.8.8"})
            assertFalse(AudioInvite.allowed(java.net.InetAddress.getByName(bad)));
        for (String good : new String[]{"100.64.0.1","100.127.255.254"})
            assertEquals(good, new AudioInvite(DEMO.replace("192.168.10.5", good)).address.getHostAddress());
    }

    @Test public void listenTabUsesThemeAndDialogUsesStartColor() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity activity = screen.get();
            View root = activity.findViewById(android.R.id.content);
            Button tab = (Button)find(root, "Listen");
            Button share = (Button)find(root, "Share");
            share.performClick();
            int selected = share.getCurrentTextColor();
            tab.performClick();
            assertEquals(selected, tab.getCurrentTextColor());
            new AdbSetup(activity, "192.0.2.10", 0, null);
            ShadowLooper.idleMainLooper();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            Button listen = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            assertEquals("Listen", listen.getText().toString());
            assertEquals(Palette.Action.START.ink(Palette.dark(activity)), listen.getCurrentTextColor());
            dialog.dismiss();
        }
    }

    @Test public void themeIsOutsideExtraAndAboveFaq() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            View extra = find(root, "Extra · App preferences");
            View theme = find(root, Palette.label(screen.get()));
            ViewGroup group = (ViewGroup) extra.getParent();
            assertSame(group, theme.getParent());
            View backup = find(root, "Backup and restore");
            assertSame(backup, group.getChildAt(group.indexOfChild(theme) + 1));
            assertTrue(backup.isShown());
            assertSame(find(root, "FAQ & Help"), group.getChildAt(group.indexOfChild(theme) + 2));
            assertTrue(theme.isShown());
            extra.performClick();
            assertTrue(theme.isShown());
        }
    }

    @Test public void tcpAudioDefaultsOnAndMediaStaysIndependent() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity activity = screen.get();
            find(activity.findViewById(android.R.id.content), "Extra · App preferences").performClick();
            Switch check = (Switch)find(activity.getWindow().getDecorView(), "Direct media controls");
            View root = activity.findViewById(android.R.id.content);
            Switch pcm = (Switch)find(root, "Switch to PCM if Opus fails");
            assertEquals(check.getSwitchMinWidth(), pcm.getSwitchMinWidth());
            assertEquals(check.getThumbDrawable().getCurrent().getIntrinsicWidth(),
                    pcm.getThumbDrawable().getCurrent().getIntrinsicWidth());
            ViewGroup row = (ViewGroup) check.getParent();
            assertNotNull(row.getBackground());
            assertNotNull(((View) pcm.getParent()).getBackground());
            assertEquals(row.getChildAt(1).getLayoutParams().width, pcm.getPaddingEnd());
            assertTrue(check.isChecked());
            check.performClick();
            find(root, "Audio transport · Direct TCP").performClick();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            View form = dialog.getWindow().getDecorView();
            Switch fallback = (Switch)find(form, "Fall back to ADB transport");
            assertFalse(fallback.isChecked());
            fallback.performClick();
            dialog.getButton(-1).performClick();
            org.robolectric.shadows.ShadowLooper.idleMainLooper();
            assertTrue(TcpAudio.allowFallback(activity));
            find(root, "Share").performClick();
            assertFalse(find(root, "ADB capture").isLongClickable());
            find(root, "Listen").performClick();
            assertTrue(find(root, "On this device").performLongClick());
            dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            form = dialog.getWindow().getDecorView();
            fallback = (Switch)find(form, "Fall back to ADB transport");
            assertTrue(fallback.isChecked());
            find(form, "Via ADB").performClick();
            assertFalse(fallback.isEnabled());
            dialog.getButton(-1).performClick();
            org.robolectric.shadows.ShadowLooper.idleMainLooper();
            assertNotNull(find(root, "Audio transport · Via ADB"));
            assertFalse(activity.getSharedPreferences("direct", 0).getBoolean("audioTcp", true));
        }
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity activity = screen.get();
            View root = activity.findViewById(android.R.id.content);
            find(root, "Extra · App preferences").performClick();
            assertFalse(((Switch)find(root, "Direct media controls")).isChecked());
            find(root, "Audio transport · Via ADB").performClick();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            View form = dialog.getWindow().getDecorView();
            find(form, "Direct TCP (recommended)").performClick();
            Switch fallback = (Switch)find(form, "Fall back to ADB transport");
            assertTrue(fallback.isEnabled());
            assertTrue(fallback.isChecked());
            fallback.performClick();
            dialog.getButton(-1).performClick();
            org.robolectric.shadows.ShadowLooper.idleMainLooper();
            assertFalse(TcpAudio.allowFallback(activity));
            assertTrue(activity.getSharedPreferences("direct", 0).getBoolean("audioTcp", false));
        }
    }

    @Test public void tcpAudioPreservesFragmentedAudioAndCountsBytes() throws Exception {
        byte[] frame = new byte[32771];
        new java.util.Random(1).nextBytes(frame);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        TcpAudioRelay.copy(new java.io.ByteArrayInputStream(frame) {
            @Override public int read(byte[] b, int offset, int len) {
                return super.read(b, offset, Math.min(37, len));
            }
        }, out);
        LocalAdb.Traffic stats = new LocalAdb.Traffic();
        stats.tcp = true;
        java.io.DataInputStream audio = new java.io.DataInputStream(TcpAudio.meter(
                new java.io.ByteArrayInputStream(out.toByteArray()), stats));
        byte[] received = new byte[frame.length];
        audio.readFully(received);
        assertArrayEquals(frame, received);
        assertEquals(-1, audio.read());
        assertTrue(stats.sample(1000).startsWith("Direct TCP · TLS · 32771 B/s"));
    }

    @Test public void tcpAudioRejectsTruncatedAndUnboundedTickets() throws Exception {
        for (String invalid : new String[]{"cpy1/", "a\tb\n", new String(new char[151]).replace((char)0,'a') + "\n"}) {
            try {
                TcpAudioRelay.readInvite(new java.io.ByteArrayInputStream(invalid.getBytes("US-ASCII")));
                fail("Expected malformed invitation to be rejected");
            } catch (java.io.IOException expected) {}
        }
    }

    @Test public void tcpMediaOnlyAcceptsItsTicketAndAllowedCommands() throws Exception {
        for (String mode : new String[]{"controls","readOnly","wrongTicket"}) {
            java.io.PipedInputStream pipe = new java.io.PipedInputStream();
            java.io.PrintStream output = new java.io.PrintStream(new java.io.PipedOutputStream(pipe), true);
            StringBuilder received = new StringBuilder();
            java.util.concurrent.FutureTask<Void> server = new java.util.concurrent.FutureTask<>(() -> {
                MediaLink.serve(output, command -> {
                    received.append((char)command);
                    return "{\"app\":\"com.player\",\"title\":\"Mélodie\",\"duration\":10000,\"position\":4567,\"state\":2}";
                }, !"readOnly".equals(mode));
                return null;
            });
            new Thread(server).start();
            org.json.JSONObject hello = AdbMedia.response(pipe);
            try (java.net.Socket client = new java.net.Socket("127.0.0.1", AdbMedia.endpoint(hello))) {
                client.setSoTimeout(2000);
                String ticket = "wrongTicket".equals(mode) ? "x".repeat(36) : hello.getString("ticket");
                String commands = "controls".equals(mode) ? "?ibrpsfn" : "readOnly".equals(mode) ? "?" : "";
                client.getOutputStream().write((ticket + commands).getBytes("US-ASCII"));
                for (int i = 0; i < commands.length(); i++) {
                    NowPlaying sample = NowPlaying.parse(new org.json.JSONObject(MediaLink.read(client.getInputStream())), null);
                    assertEquals("Mélodie", sample.title);
                    assertEquals(4567, sample.currentPosition());
                    assertEquals(10000, sample.duration);
                }
                if (!commands.isEmpty()) client.getOutputStream().write("readOnly".equals(mode) ? 's' : 'S');
                assertEquals(-1, client.getInputStream().read());
                server.get(2, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(commands, received.toString());
            }
        }
    }

    @Test public void tcpRejectsBadEndpointsAndTruncatedOrOversizedResponses() throws Exception {
        org.json.JSONObject hello = new org.json.JSONObject().put("protocol",1).put("port",443)
                .put("ticket",java.util.UUID.randomUUID().toString());
        try { AdbMedia.endpoint(hello); fail(); } catch (java.io.IOException expected) {}
        hello.put("port",30000).put("ticket","invalid");
        try { AdbMedia.endpoint(hello); fail(); } catch (java.io.IOException expected) {}
        for (int length : new int[]{-1,0,65537,8}) {
            byte[] header = java.nio.ByteBuffer.allocate(4).putInt(length).array();
            try { MediaLink.read(new java.io.ByteArrayInputStream(header)); fail(); }
            catch (java.io.IOException expected) {}
        }
    }

    private static final String DEMO = "cpy1/192.168.10.5/56432/" + "ab".repeat(32) + "/" + "f0".repeat(16);
    private static View find(View root, String text) {
        ArrayList<View> found = new ArrayList<>();
        root.findViewsWithText(found, text, View.FIND_VIEWS_WITH_TEXT);
        for (View v : found)
            if (v instanceof TextView && text.contentEquals(((TextView)v).getText())) return v;
        return null;
    }

    @Test public void pairingReplyIsPostedBeforeOpeningSettings() {
        try (ActivityController<Activity> screen = Robolectric.buildActivity(Activity.class).setup()) {
            Activity view = screen.get();
            android.app.NotificationManager manager = view.getSystemService(android.app.NotificationManager.class);
            Shadows.shadowOf(manager).setNotificationsEnabled(true);
            PairReply.prepare(view, new TextView(view));
            android.app.Notification notification = Shadows.shadowOf(manager).getNotification(49);
            assertNotNull(notification);
            assertTrue((notification.flags & android.app.Notification.FLAG_ONGOING_EVENT) != 0);
            assertEquals(1, notification.actions[0].getRemoteInputs().length);
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertNull(Shadows.shadowOf(view).getNextStartedActivity());
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            ShadowLooper.idleMainLooper();
            assertEquals(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                    Shadows.shadowOf(view).getNextStartedActivity().getAction());
        }
    }

    @Test public void mixerKeepsLevelsIndependent() {
        DirectAudioService.Mix a = new DirectAudioService.Mix(), b = new DirectAudioService.Mix();
        a.level = 60;
        assertEquals(.3f, a.gain(true), .001f);
        a.muted = true;
        assertEquals(0f, a.gain(true), 0f);
        assertEquals(.5f, b.gain(true), 0f);
        a.muted = false;
        assertEquals(.6f, a.gain(false), .001f);
    }

    @Test public void mixerMuteAndSpeakerChangeTargetOneSource() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioService.Mix a = new DirectAudioService.Mix(), b = new DirectAudioService.Mix();
            a.direct = true;
            a.name = "Living room";
            DirectAudioService.mixes[0] = a;
            DirectAudioService.mixes[1] = b;
            DirectAudioService.active = DirectAudioService.receiving = true;
            DirectAudioService.occupied = DirectAudioService.ready = 3;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            View root = screen.get().findViewById(android.R.id.content);
            find(root, "Mute").performClick();
            assertTrue(a.muted);
            assertFalse(b.muted);
            find(root, "This device").performClick();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            dialog.getListView().performItemClick(null, 1, 1);
            ShadowLooper.idleMainLooper();
            Intent request = Shadows.shadowOf(screen.get()).getNextStartedService();
            assertEquals("route", request.getAction());
            assertEquals(0, request.getIntExtra("slot", -1));
            assertEquals(2, request.getIntExtra("route", -1));
        } finally {
            DirectAudioService.mixes[0] = DirectAudioService.mixes[1] = null;
            DirectAudioService.active = DirectAudioService.receiving = false;
            DirectAudioService.occupied = DirectAudioService.ready = 0;
        }
    }

    @Test public void mediaControlsTargetOnlyTheSelectedSource() throws Exception {
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY, AudioControl.mediaKey('p'));
        assertEquals(KeyEvent.KEYCODE_MEDIA_PAUSE, AudioControl.mediaKey('s'));
        assertEquals(0, AudioControl.mediaKey('P'));
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioService.Mix a = new DirectAudioService.Mix(), b = new DirectAudioService.Mix();
            b.remote = b.details = b.sourcePaused = true;
            DirectAudioService.mixes[0] = a;
            DirectAudioService.mixes[1] = b;
            DirectAudioService.active = DirectAudioService.receiving = true;
            DirectAudioService.occupied = DirectAudioService.ready = 3;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            View root = screen.get().findViewById(android.R.id.content);
            assertNull(find(root, "Source media controls"));
            ArrayList<View> buttons = new ArrayList<>();
            root.findViewsWithText(buttons, "Play · Source 2", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
            assertEquals(1, buttons.size());
            LinearLayout row = (LinearLayout)buttons.get(0).getParent();
            assertEquals(LinearLayout.HORIZONTAL, row.getOrientation());
            assertEquals(6, row.getChildCount());
            String[] order = {"Previous", "Rewind", "Play", "Fast-forward", "Next", "Refresh media info"};
            for (int i = 0; i < order.length; i++) {
                assertTrue(row.getChildAt(i) instanceof ImageButton);
                assertEquals(order[i] + " · Source 2", row.getChildAt(i).getContentDescription());
                assertTrue(row.getChildAt(i).isShown());
                row.getChildAt(i).performClick();
            }
            b.sourcePaused = false;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertEquals("Pause · Source 2", buttons.get(0).getContentDescription());
            b.sourcePaused = true; // State changed, but Pause is still visible.
            buttons.get(0).performClick();
            for (int key : new int[]{'b','r','p','f','n','?','s'}) {
                Intent request = Shadows.shadowOf(screen.get()).getNextStartedService();
                assertEquals("media", request.getAction());
                assertEquals(1, request.getIntExtra("slot", -1));
                assertEquals(b.id, request.getIntExtra("source", -1));
                assertEquals(key, request.getIntExtra("key", -1));
            }
        } finally {
            DirectAudioService.mixes[0] = DirectAudioService.mixes[1] = null;
            DirectAudioService.active = DirectAudioService.receiving = false;
            DirectAudioService.occupied = DirectAudioService.ready = 0;
        }
    }

    @Test public void captureIgnoresUnpairedOrLegacyAddresses() {
        Context c = RuntimeEnvironment.getApplication();
        String ip = "192.168.10.5";
        SharedPreferences prefs = c.getSharedPreferences("direct", 0);
        prefs.edit().putString("lastTv", ip).putInt(SharingDevices.key(ip)+"TlsPort", 44444).apply();
        assertNull(AdbMedia.paired(c, ip, value -> fail()));
        prefs.edit().putBoolean(SharingDevices.key(ip)+"Wireless", true).apply();
        assertNull(AdbMedia.paired(c, ip, value -> fail()));
        prefs.edit().clear().apply();
    }

    private static MediaController controller(MediaSessionManager sessions, String app, int state, String title) {
        MediaController player = org.robolectric.shadow.api.Shadow.newInstanceOf(MediaController.class);
        Shadows.shadowOf(player).setPackageName(app);
        Shadows.shadowOf(player).setPlaybackState(new PlaybackState.Builder().setState(state, 4200, 1f).build());
        Shadows.shadowOf(player).setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Artist")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, 91000)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, Bitmap.createBitmap(256,128, Bitmap.Config.ARGB_8888))
                .build());
        Shadows.shadowOf(sessions).addController(player);
        return player;
    }

    @Test public void sourceSessionChangesPlayersAndExcludesTheReceiver() throws Exception {
        MediaSessionManager sessions = RuntimeEnvironment.getApplication().getSystemService(MediaSessionManager.class);
        controller(sessions, "local.tablet.companion", PlaybackState.STATE_PLAYING, "Ignore");
        assertEquals("empty", MediaReader.read(sessions, null).getString("error"));
        MediaController first = controller(sessions, "app.one", PlaybackState.STATE_PAUSED, "Song");
        MediaController second = controller(sessions, "app.two", PlaybackState.STATE_PLAYING, "Video");
        org.json.JSONObject now = MediaReader.read(sessions, null);
        assertEquals("Video", now.getString("title"));
        assertFalse(MediaReader.dispatch(sessions, "app.one", 'p'));
        assertTrue(NowPlaying.parse(now, null).transport("TCP · ").artwork);
        assertEquals(PlaybackState.ACTION_PLAY, MediaReader.action('p'));
        assertEquals(PlaybackState.ACTION_PAUSE, MediaReader.action('s'));
        assertEquals(0, MediaReader.action('S'));
        assertEquals("Artist", now.getString("artist"));
        assertEquals(91000, now.getLong("duration"));
        assertTrue(now.getLong("position") >= 4200);
        assertTrue(now.has("art"));
        Shadows.shadowOf(second).setPlaybackState(new PlaybackState.Builder().setState(2, 6200, 0).build());
        Shadows.shadowOf(first).setPlaybackState(new PlaybackState.Builder().setState(3, 5000, 1).build());
        assertEquals("Song", MediaReader.read(sessions, null).getString("title"));
        Shadows.shadowOf(first).setMetadata(null);
        assertEquals("app.one", MediaReader.read(sessions, null).getString("app"));
        Shadows.shadowOf(sessions).clearControllers();
    }

    @Test public void mediaFallbackKeepsTitlePositionAndStateFromSameActiveApp() throws Exception {
        String raw = "  package=com.paused\n  active=true\n  state=PlaybackState {state=2, position=8000}\n"
                + "  metadata: size=3, description=Old, Another, Album\n"
                + "  package=local.tablet.companion\n  active=true\n  state=PlaybackState {state=3, position=55}\n"
                + "  package=com.video\n  active=true\n  state=PlaybackState {state=PLAYING(3), position=60000, buffered position=200000, speed=1.0, updated=1000}\n"
                + "  metadata: size=4, description=Title, Artist, Album\n  duration=272000\nuptime=3.0";
        NowPlaying info = NowPlaying.dump(raw, "test");
        assertEquals("com.video",info.app);
        assertEquals("Title · Artist\nPlaying · 1:02 / 4:32", info.caption());
        assertEquals(62000, info.position);
        assertTrue(NowPlaying.dump("Permission Denial: media_session", "test").caption().contains("denied"));
        assertTrue(NowPlaying.dump("", "test").caption().contains("No readable"));
        assertEquals("Old", NowPlaying.dump(raw.replace("active=true\n  state=PlaybackState {state=PLAYING",
                "active=false\n  state=PlaybackState {state=PLAYING"), "test").title);
    }

    @Test public void mediaSnapshotsAndFramesDoNotChangePcm() throws Exception {
        String response = "warning\r\nCPYMEDIA {\"title\":\"Track\",\"artist\":\"Artist\",\"state\":2,\"position\":12000}\r\n";
        org.json.JSONObject value = AdbMedia.response(new java.io.ByteArrayInputStream(response.getBytes("UTF-8")));
        NowPlaying info = NowPlaying.parse(value, null);
        assertEquals("Track · Artist\nPaused · 0:12", info.caption());
        assertEquals(12000, info.currentPosition());
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        MediaFrames.send(bytes, value.toString().getBytes("UTF-8"), new byte[]{0,0,0,0,1,2,3,4},4);
        MediaFrames.send(bytes, null, new byte[]{0,0,0,0,5,6,7,8},4);
        ArrayList<NowPlaying> updates = new ArrayList<>();
        java.io.DataInputStream data = new java.io.DataInputStream(new MediaFrames(
                new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray())),
                json -> updates.add(MediaFrames.decode(json, null))));
        byte[] pcm = new byte[8];
        data.readFully(pcm);
        assertArrayEquals(new byte[]{1,2,3,4,5,6,7,8},pcm);
        assertEquals(1,updates.size());
        assertTrue(info.samePlayback(updates.get(0)));
        assertTrue(MediaFrames.decode(new byte[]{0}, null).caption().contains("Unreadable"));
    }

    @Test public void discoveredPortsStaySeparate() throws Exception {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            SharingDevices.Scan scan = new SharingDevices.Scan(screen.get(), (ip, number, legacy) -> fail());
            String ip = "192.168.10.5";
            scan.search.result.found(SharingDevices.PAIR, ip, 31001);
            assertEquals(0, (int)scan.found.get(ip));
            scan.search.result.found(SharingDevices.CONNECT, ip, 31002);
            scan.search.result.found(SharingDevices.LEGACY, ip, 5556);
            scan.search.result.found(SharingDevices.PAIR, ip, 31003);
            assertEquals(31002, (int)scan.found.get(ip));
            assertEquals(5556, (int)scan.legacy.get(ip));
            assertEquals(31002, SharingDevices.refresh(screen.get(), ip, 31002));
            scan.search.stop();
        }
    }

    @Test public void textFallbackRecognizesPlayersAndCachesBadges() {
        String report = "package=com.google.android.apps.youtube.music\nactive=true\n"
                + "state=PlaybackState {state=3}\nmetadata: description=Hope, Tim Legend, Album";
        NowPlaying source = NowPlaying.dump(report, "media manager unavailable");
        assertEquals("YouTube Music", source.label);
        assertTrue(source.caption().contains("YouTube Music"));
        assertSame(PlayerBadge.draw(source.app), source.art);
        assertFalse(source.artwork);
        Bitmap icon = Bitmap.createBitmap(96,96,Bitmap.Config.ARGB_8888);
        NowPlaying enhanced = source.withPlayer("YouTube Music", icon);
        assertSame(icon, enhanced.art);
        assertTrue(enhanced.diagnostic.contains("App icon"));
        assertSame(PlayerBadge.draw("org.mozilla.firefox"), PlayerBadge.draw("com.android.chrome"));
        assertEquals("podcast",PlayerBadge.category("org.antennapod"));
        assertEquals("video",PlayerBadge.category("com.video"));
        assertEquals("music",PlayerBadge.category("org.music"));
        assertEquals("audio",PlayerBadge.category("org.unknown"));
        for (String id : new String[]{"com.netflix.ninja", "com.amazon.avod", "com.spotify.music",
                "com.crunchyroll.crunchyroid", "com.google.android.youtube"}) {
            assertFalse(PlayerBadge.name(id).isEmpty());
            assertNotSame(source.art, PlayerBadge.draw(id));
        }
    }

    @Test public void artworkOutranksIconsAndNeverFollowsAnAppSwitch() throws Exception {
        org.json.JSONObject value = new org.json.JSONObject().put("app","com.spotify.music")
                .put("art","iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        NowPlaying first = NowPlaying.parse(value,null);
        assertTrue(first.artwork);
        assertSame(first.art,first.withPlayer("Spotify",PlayerBadge.draw(first.app)).art);
        value.remove("art");
        value.put("sameArt",true);
        assertSame(first.art,NowPlaying.parse(value,first).art);
        NowPlaying switched = NowPlaying.parse(value.put("app","com.netflix.ninja"),first);
        assertFalse(switched.artwork);
        assertEquals("Netflix",switched.label);
        assertNotSame(first.art,switched.art);
    }

    @Test public void thumbnailRejectsExternalAndCrossUserUris() {
        Context c = RuntimeEnvironment.getApplication();
        for (String uri : new String[]{"file:///a", "https://example.com/image", "content://10@player/art"})
            assertNull(MediaReader.thumbnail(c, "player", android.net.Uri.parse(uri)));
    }

    @Test public void discoveredLegacyChoiceKeepsWirelessPortSeparate() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            new AdbSetup(screen.get(), "192.168.10.5", 36543, true, i -> fail());
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            View form = dialog.getWindow().getDecorView();
            assertTrue(((RadioButton)find(form, "Legacy ADB · unencrypted")).isChecked());
            assertNotNull(find(form, "5555"));
            find(form, "Wireless debugging · encrypted").performClick();
            assertNotNull(find(form, "36543"));
            dialog.dismiss();
        }
    }

    @Test public void wirelessAndLegacyInputsAreDistinct() throws Exception {
        assertTrue(WirelessAdb.validCode("012345"));
        for (String invalid : new String[]{"12345", "1234567", "12 345", "12345x"})
            assertFalse(WirelessAdb.validCode(invalid));
        assertEquals(1024, WirelessAdb.port("1024"));
        assertEquals(65535, WirelessAdb.port("65535"));
        for (String invalid : new String[]{"0", "1023", "-5555", "65536", "123456", "5555:5555", ""}) {
            try { WirelessAdb.port(invalid); fail(); } catch (java.io.IOException expected) {}
        }
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity view = screen.get();
            view.onActivityResult(25, Activity.RESULT_OK, new Intent().putExtra("invite", "cpyadb/192.168.10.5"));
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            View root = dialog.getWindow().getDecorView();
            assertTrue(((RadioButton)find(root, "Wireless debugging · encrypted")).isChecked());
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            assertTrue(dialog.isShowing());
            assertNotNull(find(root, "Pair with code first."));
            assertNull(Shadows.shadowOf(view).getNextStartedService());
            find(root, "Legacy ADB · unencrypted").performClick();
            find(root, "Manage legacy ADB").performClick();
            find(root, "Disable legacy ADB").performClick();
            android.app.AlertDialog confirm = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertNotSame(dialog, confirm);
            confirm.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
            assertNull(Shadows.shadowOf(view).getNextStartedService());
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            Intent request = Shadows.shadowOf(view).getNextStartedService();
            assertEquals(5555, request.getIntExtra("adbPort", 0));
            assertFalse(request.getBooleanExtra("adbWireless", true));
            assertFalse(view.getSharedPreferences("direct", 0).getBoolean("captureHere", false));
        }
    }

    @Test public void explicitSyncOptOutAndManualPcmAreIndependent() {
        Context c = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = c.getSharedPreferences("direct", 0);
        prefs.edit().putBoolean("autoSync", false).putBoolean("adbOpus", false).apply();
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity view = screen.get();
            View root = view.findViewById(android.R.id.content);
            find(root, "Extra · App preferences").performClick();
            assertFalse(((Switch)find(root, "Automatic synchronization")).isChecked());
            String old = "192.168.10.1", ip = "192.168.10.2";
            prefs.edit().putString("lastTv", old).putInt("remoteTlsPort", 33333).apply();
            Intent[] request = {null};
            new AdbSetup(view, ip, 33334, i -> request[0] = i);
            ShadowLooper.idleMainLooper();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            View form = dialog.getWindow().getDecorView();
            assertTrue(((RadioButton)find(form, "Opus · 192 kbps solo · 128 kbps dual")).isChecked());
            assertNotNull(find(form, "33334"));
            find(form, "Legacy ADB · unencrypted").performClick();
            find(form, "PCM · Lossless").performClick();
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            assertFalse(request[0].getBooleanExtra("adbOpus", true));
            assertEquals(2, SharingDevices.saved(prefs).size());
            SharingDevices.forget(prefs, ip);
            assertEquals(java.util.Collections.singleton(old), SharingDevices.saved(prefs));
            assertEquals(33333, prefs.getInt(SharingDevices.key(old) + "TlsPort", 0));
        }
    }

    @Test public void wirelessSelectionKeepsItsOwnConnectionPort() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity view = screen.get();
            String target = "192.168.10.5";
            view.getSharedPreferences("wirelessAdb", 0).edit().putString(target, "paired").apply();
            view.getSharedPreferences("direct", 0).edit().putString("lastTv", target)
                    .putBoolean("remoteWireless", true).putInt("remoteTlsPort", 38677).apply();
            view.onActivityResult(25, Activity.RESULT_OK, new Intent().putExtra("invite", "cpyadb/" + target));
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            View root = dialog.getWindow().getDecorView();
            find(root, "Legacy ADB · unencrypted").performClick();
            find(root, "Wireless debugging · encrypted").performClick();
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            Intent request = Shadows.shadowOf(view).getNextStartedService();
            assertEquals(target, request.getStringExtra("tvAddress"));
            assertEquals(38677, request.getIntExtra("adbPort", 0));
            assertTrue(request.getBooleanExtra("adbWireless", false));
        }
    }

    @Test public void wirelessRejectsPlainAdbBeforeAnyAuthorization() throws Exception {
        java.io.ByteArrayOutputStream sent = new java.io.ByteArrayOutputStream();
        java.net.Socket plain = new java.net.Socket() {
            public java.io.InputStream getInputStream() {
                return new java.io.ByteArrayInputStream(com.tananaev.adblib.AdbProtocol.generateConnect());
            }
            public java.io.OutputStream getOutputStream() { return sent; }
        };
        try { WirelessAdb.negotiate(plain); fail(); } catch (java.io.IOException expected) { }
        assertEquals(1048576, java.nio.ByteBuffer.wrap(sent.toByteArray()).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(8));
    }

    @Test public void adbRouteRequiresExplicitChoice() throws Exception {
        assertEquals("audio_source=output", LocalAdb.audioOptions(false));
        assertEquals("audio_source=playback audio_dup=true", LocalAdb.audioOptions(true));
        assertTrue(new AudioInvite(DEMO.replace("cpy1/", "cpyr/")).enroll);
        assertFalse(new AudioInvite(DEMO.replace("cpy1/", "cpyb/")).enroll);
        assertEquals("192.168.1.12", LocalAdb.address("192.168.1.12").getHostAddress());
        for (String invalid : new String[]{"localhost", "127.0.0.1", "8.8.8.8", "192.168.1.1:5555"}) {
            try { LocalAdb.address(invalid); fail(); } catch (java.io.IOException expected) {}
        }
        assertArrayEquals(new byte[]{68,65,84,65,1,2,0,0}, LocalAdb.header("DATA",513));
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity view = screen.get();
            View root = view.findViewById(android.R.id.content);
            assertNotNull(find(root, "ADB capture"));
            assertNotNull(find(root, "Via PC bridge"));
            find(root, "On this device").performClick();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(dialog.isShowing());
            assertNotNull(find(dialog.getWindow().getDecorView(), "Wireless debugging · encrypted"));
            assertNull(Shadows.shadowOf(view).getNextStartedService());
            dialog.dismiss();
        }
    }

    @Test public void listeningToTvNeedsNoCaptureExperiment() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity view = screen.get();
            SharedPreferences prefs = view.getSharedPreferences("direct", 0);
            prefs.edit().putBoolean("localAdb", true).apply();
            view.onActivityResult(25, Activity.RESULT_OK, new Intent().putExtra("invite", "cpyadb/192.168.10.5"));
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertEquals("Listen", dialog.getButton(DialogInterface.BUTTON_POSITIVE).getText().toString());
            assertFalse(prefs.getBoolean("captureHere", false));
            assertNull(Shadows.shadowOf(view).getNextStartedService());
            dialog.dismiss();
        }
    }

    @Test public void cameraFillsOnlyValidInvitesWithoutStartingAudio() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        assertFalse(DirectAudioActivity.audioFirst(c));
        Shadows.shadowOf(c.getPackageManager()).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true);
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity view = screen.get();
            java.lang.reflect.Field field = DirectAudioActivity.class.getDeclaredField("invitation");
            field.setAccessible(true);
            EditText input = (EditText)field.get(view);
            View camera = ((ViewGroup)input.getParent()).getChildAt(1);
            assertTrue(camera.isShown());
            view.onActivityResult(25, Activity.RESULT_OK, new Intent().putExtra("invite", "https://example.com"));
            assertEquals("", input.getText().toString());
            view.onActivityResult(25, Activity.RESULT_OK, new Intent().putExtra("invite", DEMO));
            assertEquals(DEMO, input.getText().toString());
            assertFalse(DirectAudioService.active);
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test public void qrRoundTrip() throws Exception {
        checkCode(DEMO);
        checkCode(DEMO.replace("192.168.10.5", "100.85.51.23"));
        checkCode(DEMO.replace("cpy1/", "cpyb/"));
        checkCode(DEMO.replace("cpy1/", "cpy2/" + AudioPair.UNTIL_REMOVED + "/"));
        checkCode("cpyadb/192.168.10.5");
        String video = DEMO.replace("cpy1/", "cpyv/");
        checkCode(video);
        assertEquals(new AudioInvite(DEMO).pin, ScreenPanel.parse(video).pin);
        try { ScreenPanel.parse(DEMO); fail("audio invite accepted"); }
        catch (java.io.IOException expected) {}
        try { new AudioInvite(video); fail("video invite accepted"); }
        catch (java.io.IOException expected) {}
        checkCode(DEMO.replace("cpy1/", "cpy2/10080/"));
    }

    @Test public void pairingQrRequiresCurrentPc() throws Exception {
        String pin = "a".repeat(64), payload = "cpypair1/" + pin + "/00001234";
        assertEquals("00001234", ScanActivity.pairCode(payload, pin));
        assertNull(ScanActivity.pairCode(payload, "b".repeat(64)));
        assertNull(ScanActivity.pairCode(payload + "0", pin));
        assertNull(ScanActivity.pairCode(DEMO, pin));
    }

    private void checkCode(String invite) throws Exception {
        Bitmap bitmap = ScanActivity.renderCode(invite);
        int size = bitmap.getWidth();
        int[] pixels = new int[size * size];
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size);
        byte[] luma = new byte[pixels.length];
        for (int i=0; i<pixels.length; i++) luma[i]=(byte)pixels[i];
        assertEquals(invite, ScanActivity.decode(luma, size, size));
        assertNull(ScanActivity.decode(new byte[size*size], size, size));
    }

    @Test public void tvDefaultAndRememberedMode() {
        Context c = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(c.getPackageManager()).setSystemFeature("amazon.hardware.fire_tv", true);
        assertTrue(DirectAudioActivity.audioFirst(c));
        try (ActivityController<MainActivity> main = Robolectric.buildActivity(MainActivity.class).setup()) {
            assertTrue(main.get().isFinishing());
            assertEquals(DirectAudioActivity.class.getName(),
                    Shadows.shadowOf(main.get()).getNextStartedActivity().getComponent().getClassName());
        }
        DirectAudioActivity.setAudioFirst(c, false);
        assertFalse(DirectAudioActivity.audioFirst(c));
        try (ActivityController<MainActivity> main = Robolectric.buildActivity(MainActivity.class).setup()) {
            assertFalse(main.get().isFinishing());
            find(main.get().findViewById(android.R.id.content), "Audio streaming").performClick();
            assertFalse(DirectAudioActivity.audioFirst(c));
        }
        try (ActivityController<DirectAudioActivity> audio = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            find(audio.get().findViewById(android.R.id.content), "Extra · App preferences").performClick();
            find(audio.get().findViewById(android.R.id.content), "Open Audio streaming at launch").performClick();
            assertTrue(DirectAudioActivity.audioFirst(c));
        }
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    public void tvStatusAndControls() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            assertTrue(find(root, "Start sharing").isFocusable());
            assertNotNull(find(root, "Mirroring controls"));
            DirectAudioService.active = true;
            DirectAudioService.invitation = DEMO;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertNotNull(find(root, "Copy one-time invite"));
            assertNotNull(find(root, "Stop sharing"));
            DirectAudioService.invitation = "";
            DirectAudioService.status = "Sending media audio";
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertNull(find(root, "Copy one-time invite"));
            assertNull(find(root, "Connect"));
        } finally {
            DirectAudioService.status = DirectAudioService.invitation = "";
            DirectAudioService.active = false;
        }
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    public void bridgeShortcutShowsListenerWithoutStartingAStream() {
        Intent shortcut = new Intent(RuntimeEnvironment.getApplication(), DirectAudioActivity.class)
                .putExtra("showListen", true);
        try (ActivityController<DirectAudioActivity> screen =
                     Robolectric.buildActivity(DirectAudioActivity.class, shortcut).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            assertTrue(find(root, "Listen").isSelected());
            assertNotNull(find(root, "Connect"));
            assertNull(find(root, "Start sharing"));
            find(root, "FAQ & Help").performClick();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(dialog.isShowing());
            dialog.dismiss();
            assertFalse(DirectAudioService.active);
            assertNull(Shadows.shadowOf(screen.get()).getNextStartedService());
        }
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    public void tvShareUsesNativeCaptureUntilExplicitOptIn() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            assertTrue(find(root, "Share").isSelected());
            assertTrue(find(root, "Android capture").isSelected());
            find(root, "ADB capture").performClick();
            assertNotNull(find(root, "Show address QR"));
            assertNull(find(root, "Start sharing"));
            String local = "Start local ADB capture · Experimental";
            assertNull(find(root, local));
            find(root, "Extra · App preferences").performClick();
            assertNull(find(root, "Enable ADB capture on this device"));
            assertNull(find(root, local));
            find(root, "Android capture").performClick();
            assertNotNull(find(root, "Start sharing"));
            assertNull(Shadows.shadowOf(screen.get()).getNextStartedService());
        }
    }

    @Test public void opusFramingChecksFlagsAndLength() throws Exception {
        byte[] bytes = {0,0,1,0};
        assertEquals(256, OpusInput.size(new java.io.DataInputStream(
                new java.io.ByteArrayInputStream(bytes)), OpusInput.CONFIG, true));
        for (long invalid : new long[]{Long.MIN_VALUE, OpusInput.CONFIG}) {
            try {
                OpusInput.size(new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes)), invalid, false);
                fail();
            } catch (java.io.IOException expected) {}
        }
    }

    @Test public void restartTargetsOneIncomingSourceOnly() {
        DirectAudioService.active = DirectAudioService.receiving = true;
        DirectAudioService.occupied = DirectAudioService.ready = 3;
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            find(root, "Restart").performClick();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            dialog.getListView().performItemClick(null, 1, 1);
            ShadowLooper.idleMainLooper();
            Intent action = Shadows.shadowOf(screen.get()).getNextStartedService();
            assertEquals("restart", action.getAction());
            assertEquals(1, action.getIntExtra("slot", -1));
            find(root, "Restart").performLongClick();
            org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
                    .getListView().performItemClick(null, 0, 0);
            ShadowLooper.idleMainLooper();
            org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
                    .getListView().performItemClick(null, 0, 0);
            ShadowLooper.idleMainLooper();
            Intent clear = Shadows.shadowOf(screen.get()).getNextStartedService();
            assertEquals("catchUp", clear.getAction());
            assertEquals(0, clear.getIntExtra("slot", -1));
            assertNull(Shadows.shadowOf(screen.get()).getNextStartedService());
        } finally {
            DirectAudioService.active = DirectAudioService.receiving = false;
            DirectAudioService.occupied = DirectAudioService.ready = 0;
        }
    }

    @Test public void resetDropsStaleSamplesButKeepsQueueOpen() throws Exception {
        PcmQueue q = new PcmQueue(1, 4);
        q.offer(new byte[4], 4);
        q.offer(new byte[4], 4);
        assertEquals(1, q.droppedFrames());
        q.reset();
        assertEquals(0, q.droppedFrames());
        assertEquals(0, q.depth());
        q.offer(new byte[4], 4);
        assertEquals(4, q.take(new byte[4]));
    }

    @Test public void audioDetectionIgnoresNoiseAndUnusedBytes() {
        assertFalse(DirectAudioService.hasSignal(new byte[]{32,0,-32,-1,50,1}, 4));
        assertTrue(DirectAudioService.hasSignal(new byte[]{0,-128}, 2));
        assertTrue(DirectAudioService.hasSignal(new byte[]{33,0}, 2));
        assertFalse(DirectAudioService.hasSignal(new byte[1024], 1024));
    }

    @Test public void syncDefaultsOnAndManualSyncTargetsOnlySelectedSource() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity view = screen.get();
            View root = view.findViewById(android.R.id.content);
            assertNull(find(root, "Automatic synchronization"));
            find(root, "Extra · App preferences").performClick();
            Switch sync = (Switch)find(root, "Automatic synchronization");
            assertTrue(sync.isChecked());
            sync.performClick();
            assertFalse(view.getSharedPreferences("direct", 0).getBoolean("autoSync", true));
            assertNull(find(root, "Sync now"));
            assertFalse(((Switch)find(root, "Switch to PCM if Opus fails")).isChecked());
            assertTrue(((Switch)find(root, "Reconnect stalled ADB capture")).isChecked());
            Switch startup = (Switch)find(root, "Sync once after connecting");
            assertTrue(startup.isChecked());
            startup.performClick();
            assertFalse(view.getSharedPreferences("direct", 0).getBoolean("startupSync", true));
            assertFalse(sync.isChecked());
            DirectAudioService.active = DirectAudioService.receiving = true;
            DirectAudioService.occupied = DirectAudioService.ready = 3;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            sync.performClick();
            assertTrue(DirectAudioService.autoSync);
            assertTrue(view.getSharedPreferences("direct", 0).getBoolean("autoSync", false));
            find(root, "Sync now").performClick();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertNull(Shadows.shadowOf(view).getNextStartedService());
            dialog.getListView().performItemClick(null, 1, 1);
            ShadowLooper.idleMainLooper();
            Intent request = Shadows.shadowOf(view).getNextStartedService();
            assertEquals("catchUp", request.getAction());
            assertEquals(1, request.getIntExtra("slot", -1));
            sync.performClick();
            assertFalse(DirectAudioService.autoSync);
        } finally {
            DirectAudioService.autoSync = DirectAudioService.active = DirectAudioService.receiving = false;
            DirectAudioService.occupied = DirectAudioService.ready = 0;
        }
    }

    @Test public void opusDisabledAndTruncatedHeadersReportDifferentFailures() throws Exception {
        for (byte[] bytes : new byte[][]{new byte[4], new byte[]{0,0,0,1}, new byte[2]}) {
            try {
                new OpusInput(new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes)));
                fail();
            } catch (OpusInput.CodecFailure unavailable) {
                assertEquals(4, bytes.length);
            } catch (java.io.EOFException disconnected) {
                assertEquals(2, bytes.length);
            }
        }
    }

    @Test public void presetsAndAudioControlsStayLive() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            DirectAudioService.active = DirectAudioService.receiving = true;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertNull(find(root, "Connect"));
            assertNull(find(root, "Start sharing"));
            find(root, "Low latency").performClick();
            assertEquals(QualityPcm.Mode.LOW, DirectAudioService.mode);
            find(root, "Adaptive").performClick();
            assertEquals(QualityPcm.Mode.ADAPTIVE, DirectAudioService.mode);
            find(root, "Quality").performClick();
            assertEquals(QualityPcm.Mode.QUALITY, DirectAudioService.mode);
            assertNotNull(find(root, "Channels · Stereo"));
            assertNull(find(root, "Reduce crackling"));
            find(root, "Extra · App preferences").performClick();
            find(root, "Reduce crackling").performClick();
            assertTrue(DirectAudioService.reduceClicks);
            assertTrue(DirectAudioService.active);
            assertNull(Shadows.shadowOf(screen.get()).getNextStartedService());
        } finally {
            DirectAudioService.active = DirectAudioService.receiving = DirectAudioService.reduceClicks = false;
        }
    }

    @Test public void pairingRequiresApprovalAndNeverAutoStarts() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            String pair = DEMO.replace("cpy1/", "cpy2/1440/");
            screen.get().onActivityResult(25, Activity.RESULT_OK, new Intent().putExtra("invite", pair));
            find(root, "Connect").performClick();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(dialog.isShowing());
            assertNull(Shadows.shadowOf(screen.get()).getNextStartedService());
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            ShadowLooper.idleMainLooper();
            Intent request = Shadows.shadowOf(screen.get()).getNextStartedService();
            assertEquals(1440, request.getIntExtra("minutes", 0));
            assertEquals("receive", request.getAction());
            dialog.dismiss();
        }
    }

    @Test public void savedSenderOffersManualReconnectAndForget() {
        Context c = RuntimeEnvironment.getApplication();
        long now = System.currentTimeMillis();
        c.getSharedPreferences("directSender", 0).edit().putLong("start", now)
                .putLong("end", now + 3600000).apply();
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            assertNull(find(root, "Share with paired device"));
            assertNull(Shadows.shadowOf(screen.get()).getNextStartedService());
            find(root, "Listen to saved sender").performClick();
            Intent request = Shadows.shadowOf(screen.get()).getNextStartedService();
            assertTrue(request.getBooleanExtra("saved", false));
            assertNull(request.getStringExtra("invite"));
            find(root, "Forget sender").performClick();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            ShadowLooper.idleMainLooper();
            assertEquals(0, AudioPair.expiry(c, false));
            assertNull(find(root, "Listen to saved sender"));
        }
    }

    @Test public void permanentReceiverCanBeReusedOrForgotten() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = c.getSharedPreferences("directReceiver", 0);
        javax.crypto.SecretKey key = javax.crypto.KeyGenerator.getInstance("AES").generateKey();
        AudioInvite offer = new AudioInvite(DEMO.replace("cpy1/", "cpy2/" + AudioPair.UNTIL_REMOVED + "/"));
        AudioPair.save(prefs, true, offer, "dd".repeat(16), key);
        assertEquals(Long.MAX_VALUE, AudioPair.expiry(c, true));
        assertEquals(offer.address, AudioPair.load(prefs, true, key).address);
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            find(root, "Share").performClick();
            assertNotNull(find(root, "Share with paired device"));
            assertNotNull(find(root, "Share with a new device"));
            find(root, "Forget receiver").performClick();
            ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            ShadowLooper.idleMainLooper();
            assertEquals(0, AudioPair.expiry(c, true));
            assertNull(find(root, "Share with paired device"));
            assertNotNull(find(root, "Start sharing"));
        }
    }

    @Test public void savedCredentialRoundTripAndExpiry() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = c.getSharedPreferences("directReceiver", 0);
        javax.crypto.SecretKey key = javax.crypto.KeyGenerator.getInstance("AES").generateKey();
        AudioInvite offer = new AudioInvite(DEMO.replace("cpy1/", "cpy2/60/"));
        String token = "dd".repeat(16);
        AudioPair.save(prefs, true, offer, token, key);
        AudioInvite next = AudioPair.load(prefs, true, key);
        assertEquals(token, next.secret);
        assertEquals(offer.address, next.address);
        assertEquals(offer.port, next.port);
        assertEquals(offer.pin, next.pin);
        assertEquals(0, next.minutes);
        assertFalse(prefs.getAll().toString().contains(token));
        assertTrue(AudioPair.expiry(c,true) > 0);
        prefs.edit().putLong("start", 1).putLong("end", 3600001).apply();
        assertEquals(0, AudioPair.expiry(c,true));
        assertTrue(prefs.getAll().isEmpty());
    }

    @Test public void secondAdbSourceAndCodecActionsTargetSeparateSlots() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity view = screen.get();
            View root = view.findViewById(android.R.id.content);
            DirectAudioService.active = DirectAudioService.receiving = true;
            DirectAudioService.occupied = DirectAudioService.ready = DirectAudioService.adbSources = 1;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertNotNull(find(root, "Audio codec · PCM"));
            find(root, "Add second source").performClick();
            assertNotNull(find(root, "On this device"));
            view.onActivityResult(25, Activity.RESULT_OK, new Intent().putExtra("invite", "cpyadb/192.168.10.6"));
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            View setup = dialog.getWindow().getDecorView();
            find(setup, "Legacy ADB · unencrypted").performClick();
            assertTrue(((RadioButton)find(setup, "Opus · 192 kbps solo · 128 kbps dual")).isChecked());
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            Intent add = Shadows.shadowOf(view).getNextStartedService();
            assertEquals("add", add.getAction());
            assertEquals("192.168.10.6", add.getStringExtra("tvAddress"));
            assertTrue(add.getBooleanExtra("adbOpus", false));
            DirectAudioService.occupied = DirectAudioService.ready = DirectAudioService.adbSources = 3;
            DirectAudioService.opusSources = 2;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            for (int i = 0; i < 2; i++) {
                find(root, i == 0 ? "Source 1 · PCM" : "Source 2 · Opus").performClick();
                dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
                dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
                ShadowLooper.idleMainLooper();
                Intent change = Shadows.shadowOf(view).getNextStartedService();
                assertEquals(i == 0 ? "opus" : "pcm", change.getAction());
                assertEquals(i, change.getIntExtra("slot", -1));
            }
        } finally {
            DirectAudioService.active = DirectAudioService.receiving = false;
            DirectAudioService.occupied = DirectAudioService.ready = 0;
            DirectAudioService.adbSources = DirectAudioService.opusSources = 0;
        }
    }

    @Test public void legacyAdvertisesLargePayloadOnlyOnConnect() throws Exception {
        java.io.ByteArrayOutputStream sent = new java.io.ByteArrayOutputStream();
        java.net.Socket plain = new java.net.Socket() {
            public java.io.InputStream getInputStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
            public java.io.OutputStream getOutputStream() { return sent; }
        };
        java.io.OutputStream out = new LocalAdb.Transport(plain, null).getOutputStream();
        out.write(com.tananaev.adblib.AdbProtocol.generateConnect());
        assertEquals(1048576, java.nio.ByteBuffer.wrap(sent.toByteArray()).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(8));
        sent.reset();
        out.write(new byte[]{1,2,3});
        assertArrayEquals(new byte[]{1,2,3}, sent.toByteArray());
    }

    @Test public void secondSourceUsesSeparateOneTimeCode() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            DirectAudioService.active = DirectAudioService.receiving = true;
            DirectAudioService.occupied = DirectAudioService.ready = 1;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            find(root, "Pause").performClick();
            assertEquals("pause", Shadows.shadowOf(screen.get()).getNextStartedService().getAction());
            find(root, "Add second source").performClick();
            screen.get().onActivityResult(25, Activity.RESULT_OK,
                    new Intent().putExtra("invite", DEMO.replace("cpy1/", "cpy2/60/")));
            find(root, "Listen to both").performClick();
            assertNull(Shadows.shadowOf(screen.get()).getNextStartedService());
            screen.get().onActivityResult(25, Activity.RESULT_OK, new Intent().putExtra("invite", DEMO));
            find(root, "Listen to both").performClick();
            Intent request = Shadows.shadowOf(screen.get()).getNextStartedService();
            assertEquals("add", request.getAction());
            assertEquals(DEMO, request.getStringExtra("invite"));
            DirectAudioService.ready = DirectAudioService.occupied = 3;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertNull(find(root,"Add second source"));
            assertNotNull(find(root,"Stop both"));
            find(root,"Stop source 2").performClick();
            Intent remove = Shadows.shadowOf(screen.get()).getNextStartedService();
            assertEquals("remove", remove.getAction());
            assertEquals(1, remove.getIntExtra("slot",-1));
        } finally {
            DirectAudioService.active = DirectAudioService.receiving = false;
            DirectAudioService.occupied = DirectAudioService.ready = 0;
        }
    }

    @Test public void secondListenerCanBeCancelledWithoutStoppingFirst() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            DirectAudioService.active = true;
            DirectAudioService.occupied = DirectAudioService.ready = 1;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertNull(find(root, "Pause"));
            find(root, "Add second listener").performClick();
            Intent request = Shadows.shadowOf(screen.get()).getNextStartedService();
            assertEquals("add", request.getAction());
            assertFalse(request.hasExtra("invite"));
            DirectAudioService.occupied = 3;
            DirectAudioService.invitation = DEMO;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertNotNull(find(root, "Copy one-time invite"));
            find(root, "Cancel invite").performClick();
            Intent remove = Shadows.shadowOf(screen.get()).getNextStartedService();
            assertEquals("remove", remove.getAction());
            assertEquals(1, remove.getIntExtra("slot",-1));
            assertEquals(0,DirectAudioService.freeSlot(2));
            assertEquals(-1,DirectAudioService.freeSlot(3));
        } finally {
            DirectAudioService.active = false;
            DirectAudioService.occupied = DirectAudioService.ready = 0;
            DirectAudioService.invitation = "";
        }
    }

    @Test public void captureSelectionAndCinemaAreIndependent() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            find(root, "Share").performClick();
            assertNull(find(root,"Connect"));
            find(root, "Capture · Standard").performClick();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            android.widget.ListView list = dialog.getListView();
            assertEquals(4, list.getAdapter().getCount());
            list.performItemClick(null,2,2);
            ShadowLooper.idleMainLooper();
            assertNotNull(find(root,"Capture · Native mono"));
            assertNotEquals(QualityPcm.Mode.CINEMA, DirectAudioService.mode);
            find(root,"Listen").performClick();
            find(root,"Cinema").performClick();
            assertEquals(QualityPcm.Mode.CINEMA, DirectAudioService.mode);
            assertNull(Shadows.shadowOf(screen.get()).getNextStartedService());
            find(root,"Quality").performClick();
            assertNotEquals(QualityPcm.Mode.CINEMA, DirectAudioService.mode);
            find(root,"Share").performClick();
            assertNotNull(find(root,"Capture · Native mono"));
        }
    }

    @Test public void tvDisplaysEnrollmentWithoutStartingCapture() {
        Intent qr = new Intent().putExtra("invite", DEMO.replace("cpy1/", "cpyr/"));
        try (ActivityController<BridgeQrActivity> screen = Robolectric.buildActivity(BridgeQrActivity.class, qr).setup()) {
            assertFalse(screen.get().isFinishing());
            assertNotNull(find(screen.get().findViewById(android.R.id.content), "Close · Code expires in 2 minutes"));
            assertNull(Shadows.shadowOf(screen.get()).getNextStartedService());
            assertFalse(screen.get().getIntent().hasExtra("invite"));
        }
        try (ActivityController<BridgeQrActivity> screen = Robolectric.buildActivity(BridgeQrActivity.class,
                new Intent().putExtra("invite","bad")).setup()) {
            assertTrue(screen.get().isFinishing());
        }
    }

    @Test public void onlyBridgeInviteOffersSpeakerChoice() throws Exception {
        String code = DEMO.replace("cpy1/", "cpyb/");
        assertTrue(new AudioInvite(code).bridge);
        assertFalse(new AudioInvite(DEMO).bridge);
        assertArrayEquals(new AudioInvite(DEMO).request(), new AudioInvite(code).request());
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            for (int i=0; i<4; i++) {
                screen.get().onActivityResult(25,Activity.RESULT_OK,new Intent().putExtra("invite",code));
                find(root, "Connect").performClick();
                android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
                assertNull(Shadows.shadowOf(screen.get()).getNextStartedService());
                dialog.getListView().performItemClick(null,i,i);
                ShadowLooper.idleMainLooper();
                Intent request = Shadows.shadowOf(screen.get()).getNextStartedService();
                assertEquals(i%2==1,request.getBooleanExtra("pcSpeakers",false));
                assertEquals(i>=2,request.getBooleanExtra("tvSpeakers",false));
                assertEquals(code,request.getStringExtra("invite"));
            }
        }
    }
}
