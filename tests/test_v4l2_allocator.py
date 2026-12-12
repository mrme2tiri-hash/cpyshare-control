import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import tempfile
import unittest

PATH = Path(__file__).resolve().parents[1] / 'packaging/helpers/cpyshare-control-v4l2'
loader = importlib.machinery.SourceFileLoader('cpyshare_control_v4l2', str(PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
m = importlib.util.module_from_spec(spec)
loader.exec_module(m)


class FakeBackend:
    boot_id = 'test-boot'

    def __init__(self):
        self.nodes = {
            '/dev/video0': self.identity('/dev/video0', 'Physical camera', 1),
            '/dev/video20': self.identity('/dev/video20', 'OBS', 20),
            '/dev/video21': self.identity('/dev/video21', 'Demo tablet Webcam', 21),
            '/dev/video22': self.identity('/dev/video22', 'Demo phone Webcam', 22),
        }
        self.creations = 0

    def identity(self, node, label, inode):
        return {'node': node, 'label': label, 'rdev': inode,
                'sysfs_dev': 7, 'sysfs_ino': inode}

    def existing_nodes(self):
        return set(self.nodes)

    def inspect(self, node):
        item = self.nodes.get(node)
        return dict(item) if item else None

    def create(self, label):
        self.creations += 1
        number = 1
        while f'/dev/video{number}' in self.nodes:
            number += 1
        node = f'/dev/video{number}'
        self.nodes[node] = self.identity(node, label, 1000 + self.creations)
        return node


class AllocatorTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / 'registry'
        self.registry = m.Registry(self.root, owner=os.getuid())
        self.backend = FakeBackend()

    def request(self, profile='pad', name='Test Pad', uid=1000):
        return m.ensure(self.registry, self.backend, uid, profile, name)

    def test_creates_free_output_and_reuses_it(self):
        first = self.request()
        second = self.request()
        self.assertEqual(first['status'], 'created')
        self.assertEqual(second['status'], 'reused')
        self.assertEqual(first['identity'], second['identity'])
        self.assertEqual(self.backend.creations, 1)

    def test_never_changes_preexisting_devices(self):
        before = dict(self.backend.nodes)
        self.request()
        for node, identity in before.items():
            self.assertEqual(self.backend.nodes[node], identity)

    def test_does_not_adopt_matching_foreign_label(self):
        self.backend.nodes['/dev/video9'] = self.backend.identity('/dev/video9', 'Test Pad Webcam', 9)
        self.assertNotEqual(self.request()['identity']['node'], '/dev/video9')

    def test_profiles_get_separate_outputs(self):
        one = self.request('pad')
        two = self.request('phone')
        self.assertNotEqual(one['identity']['node'], two['identity']['node'])

    def test_users_get_separate_outputs(self):
        one = self.request(uid=1000)
        two = self.request(uid=1001)
        self.assertNotEqual(one['identity']['node'], two['identity']['node'])

    def test_invalid_request_does_not_allocate(self):
        for profile in ('', '../pad', 'pad/name', 'pad name', 'x' * 129):
            with self.assertRaises(m.AllocationError):
                self.request(profile)
        self.assertEqual(self.backend.creations, 0)

    def test_long_label_is_rejected_not_truncated(self):
        with self.assertRaises(m.AllocationError):
            self.request(name='x' * 40)
        self.assertEqual(self.backend.creations, 0)

    def test_stale_boot_record_is_rejected(self):
        self.request()
        self.backend.boot_id = 'another-boot'
        with self.assertRaises(m.AllocationError):
            self.request()
        self.assertEqual(self.backend.creations, 1)

    def test_missing_owned_device_is_not_silently_replaced(self):
        record = self.request()
        del self.backend.nodes[record['identity']['node']]
        with self.assertRaises(m.AllocationError):
            self.request()
        self.assertEqual(self.backend.creations, 1)

    def test_replaced_device_with_same_name_is_rejected(self):
        record = self.request()
        self.backend.nodes[record['identity']['node']]['sysfs_ino'] += 1
        with self.assertRaises(m.AllocationError):
            self.request()

    def test_rename_is_not_done_implicitly(self):
        self.request()
        with self.assertRaises(m.AllocationError):
            self.request(name='Different Pad')

    def test_symlinked_registry_is_rejected(self):
        target = Path(self.temp.name) / 'target'
        target.mkdir()
        link = Path(self.temp.name) / 'link'
        link.symlink_to(target, target_is_directory=True)
        with self.assertRaises(m.AllocationError):
            m.Registry(link, owner=os.getuid())

    def test_writable_registry_is_rejected(self):
        self.root.chmod(0o777)
        with self.assertRaises(m.AllocationError):
            m.Registry(self.root, owner=os.getuid())

    def test_symlinked_record_is_not_followed(self):
        external = Path(self.temp.name) / 'external.json'
        external.write_text('{}')
        self.registry.path(1000, 'pad').symlink_to(external)
        with self.assertRaises(OSError):
            self.request()
        self.assertEqual(external.read_text(), '{}')

    def test_registry_records_runtime_identity_and_options(self):
        record = self.request()
        saved = json.loads(self.registry.path(1000, 'pad').read_text())
        self.assertEqual(saved['uid'], 1000)
        self.assertEqual(saved['profile'], 'pad')
        self.assertEqual(saved['identity'], record['identity'])
        self.assertTrue(saved['exclusive_caps'])
        self.assertEqual(saved['buffers'], 2)


class CallerAuthorizationTests(unittest.TestCase):
    def test_matching_pkexec_caller_is_accepted(self):
        m.check_pkexec_caller(1000, {'PKEXEC_UID': '1000'})

    def test_other_user_is_rejected(self):
        with self.assertRaises(m.AllocationError):
            m.check_pkexec_caller(1001, {'PKEXEC_UID': '1000'})

    def test_invalid_caller_values_are_rejected(self):
        for value in ('', '0', '-1', 'abc', '1000\n', '٠١'):
            with self.assertRaises(m.AllocationError):
                m.check_pkexec_caller(1000, {'PKEXEC_UID': value})

    def test_direct_administrator_path_remains_available(self):
        m.check_pkexec_caller(1000, {})

    def test_sudo_uid_cannot_override_pkexec_identity(self):
        with self.assertRaises(m.AllocationError):
            m.check_pkexec_caller(1001, {'PKEXEC_UID': '1000', 'SUDO_UID': '1001'})


if __name__ == '__main__':
    unittest.main()
