import dataclasses
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from companion import connect as app


class LeaseTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        base = Path(temp.name)
        for name, value in [("LEASE_DIR", base / "leases"), ("APK", base / "app"),
                            ("LINK_STATE", base / "link.json")]:
            change = patch.object(app, name, value)
            change.start()
            self.addCleanup(change.stop)
        app.APK.write_bytes(b"test apk")
        self.target = app.Target("demo", "serial", "serial", "identity", "USB")

    def lease(self):
        auth = app.Pairing(60)
        token = auth.pair(auth.code)
        _, pin, material = app.credentials()
        app.save_lease(self.target, auth, 43112, material)
        path = app.lease_file("demo")
        self.assertEqual(path.stat().st_mode & 0o777, 0o600)
        self.assertNotIn(token, path.read_text())
        self.assertNotIn('"pin"', path.read_text())
        return auth, token, pin

    def test_resume_verifies_the_same_key_and_needs_token_proof(self):
        auth, token, pin = self.lease()
        data = app.check_resume(dataclasses.replace(self.target, transport="Wi-Fi"))
        self.assertEqual(app.credentials(data)[1], pin)
        next_session = app.Pairing(resume=data)
        self.assertFalse(next_session.confirmed)
        app.publish("demo", "serial", next_session)
        self.assertIsNone(app.link_info()["pin"])
        self.assertTrue(next_session.accepts(token))
        self.assertFalse(next_session.accepts(data["proof"]))
        self.assertIsNone(next_session.pair(next_session.code))
        self.assertEqual(auth.expires, next_session.expires)
        with patch.object(app.time, "time", return_value=auth.expires):
            self.assertFalse(next_session.accepts(token))
            self.assertIsNone(app.load_lease("demo"))
        with patch.object(app.time, "time", return_value=auth.issued - 1):
            self.assertFalse(auth.accepts(token))

    def test_until_revoked(self):
        auth = app.Pairing(app.FOREVER)
        token = auth.pair(auth.code)
        app.save_lease(self.target, auth, 43112, app.credentials()[2])
        with patch.object(app.time, "time", return_value=auth.issued + 365 * 86400):
            saved = app.check_resume(self.target)
            self.assertTrue(app.Pairing(resume=saved).accepts(token))
            with patch.object(app, "inspect"):
                app.control("forget", "demo")
            self.assertIsNone(app.load_lease("demo"))

    def test_binding_and_revocation(self):
        self.lease()
        for change in (dict(device="second"), dict(usb="other"), dict(device_id="different")):
            with self.assertRaises(RuntimeError):
                app.check_resume(dataclasses.replace(self.target, **change))
        for mode in ("Legacy 5555", "Unverified Wi-Fi"):
            target = dataclasses.replace(self.target, transport=mode, endpoint="192.0.2.1:5555")
            with patch.object(app, "select_target", return_value=target), patch.object(app, "installed", return_value=True), patch.object(app, "properties", return_value={}), patch.object(app, "inspect"), patch.object(app, "start_link") as start:
                with self.assertRaisesRegex(RuntimeError, "Confirm"):
                    app.control("resume", "demo", target.key)
                app.control("confirm.resume", "demo", target.key)
                start.assert_called_once_with(target, resume=True)
        app.APK.write_bytes(b"different")
        with self.assertRaises(RuntimeError):
            app.check_resume(self.target)
        with patch.object(app, "inspect"), patch.object(app, "service") as service:
            app.control("forget", "demo")
            service.assert_not_called()
        self.assertFalse(app.lease_file("demo").exists())

    def test_same_signer_preserves_token_and_original_expiry_only(self):
        with patch.object(app, "apk_signer", return_value="a" * 64):
            original, token, pin = self.lease()
            app.APK.write_bytes(b"new release")
            data = app.check_resume(self.target)
            self.assertEqual(original.expires, data["expires"])
            self.assertTrue(app.Pairing(resume=data).accepts(token))
            self.assertEqual(pin, app.credentials(data)[1])
            with patch.object(app.time, "time", return_value=original.expires):
                with self.assertRaises(RuntimeError):
                    app.check_resume(self.target)
        for key in ("b" * 64, None):
            with patch.object(app, "apk_signer", return_value=key), self.assertRaises(RuntimeError):
                app.check_resume(self.target)

    def test_previous_public_build_can_migrate_without_apksigner(self):
        previous = "6a5f64f3eaf44eae01b65be739fc4ee504f50312f9cd21358d202ac48e3473ef"
        app.APK.write_bytes(Path("companion/cpyshare-companion.apk").read_bytes())
        with patch.object(app.shutil, "which", return_value=None):
            self.assertTrue(app.compatible_apk({"apk": previous}))
            self.assertFalse(app.compatible_apk({"apk": "a" * 64}))

    def test_updated_companion_requires_fresh_pairing(self):
        self.lease()
        with patch.object(app, "properties", return_value={"ActiveState": "inactive"}), \
                patch.object(app, "select_target", return_value=self.target), \
                patch.object(app, "package_status", return_value="verified"):
            self.assertTrue(app.inspect("demo")["resume"])
            app.APK.write_bytes(b"updated apk")
            state = app.inspect("demo")
            self.assertTrue(state["verified"])
            self.assertTrue(state["updated"])
            self.assertFalse(state.get("resume"))
            self.assertFalse(state["paired"])
            self.assertGreater(state["expires"], 0)  # Can still revoke the old lease.

    def test_default_and_bounds(self):
        pair = app.Pairing()
        token = pair.pair(pair.code)
        self.assertTrue(pair.accepts(token))
        self.assertFalse(pair.expires)
        self.assertFalse(app.LEASE_DIR.exists())
        for minutes in (-1, 10081):
            with self.assertRaises(ValueError):
                app.Pairing(minutes)
        with self.assertRaises(ValueError):
            app.lease_file("../x")

    def test_tls_restart_never_reissues_pin_or_extends_lease(self):
        import json
        import socket
        import ssl
        import threading
        import hashlib
        from contextlib import contextmanager

        @contextmanager
        def running(resume=None):
            with app.Bridge(self.target, 0 if resume else 15, resume) as server:
                server.update_link = lambda: app.publish("demo", "serial", server.auth)
                server.update_link()
                worker = threading.Thread(target=server.serve_forever, daemon=True)
                worker.start()
                try:
                    yield server
                finally:
                    server.shutdown()
                    worker.join(timeout=3)

        def ask(server, text, expected):
            client = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            client.check_hostname = False
            client.verify_mode = ssl.CERT_NONE
            with socket.create_connection(server.server_address, timeout=3) as raw, client.wrap_socket(raw) as stream:
                self.assertEqual(hashlib.sha256(stream.getpeercert(binary_form=True)).hexdigest(), expected)
                stream.sendall((text + "\n").encode())
                return json.loads(stream.recv(8192))

        with running() as first, patch.object(first, "pair_allowed", return_value=True):
            fingerprint = first.fingerprint
            key = ask(first, "pair " + first.auth.code, fingerprint)["token"]
            app.save_lease(self.target, first.auth, 43000, first.material)
            expires = first.auth.expires
        with running(app.check_resume(self.target)) as second, patch.object(app, "run", return_value="{}") as run:
            self.assertTrue(ask(second, "wrong status", fingerprint)["expired"])
            self.assertIsNone(app.link_info()["pin"])
            run.assert_not_called()
            self.assertEqual(ask(second, key + " status", fingerprint), {})
            self.assertEqual(app.link_info()["pin"], "")
            self.assertEqual(app.link_info()["expires"], expires)
            with patch.object(app.time, "time", return_value=expires):
                self.assertTrue(ask(second, key + " status", fingerprint)["expired"])
            run.assert_called_once()
