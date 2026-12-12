import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import stat
import tempfile
import types
import unittest
from unittest.mock import patch

PATH = Path(__file__).resolve().parents[1] / 'packaging/helpers/cpyshare-webcam-output'
loader = importlib.machinery.SourceFileLoader('cpyshare_webcam_output', str(PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
m = importlib.util.module_from_spec(spec)
loader.exec_module(m)


class WebcamOutputTests(unittest.TestCase):
    def record(self):
        return {'version':1, 'uid':1000, 'profile':'pad', 'boot_id':'boot',
                'label':'Pad Webcam', 'identity':{'node':'/dev/video7',
                'label':'Pad Webcam','rdev':1,'sysfs_dev':2,'sysfs_ino':3}}

    def validate(self, record, uid=1000, profile='pad', boot='boot', identity=None, accessible=True):
        with patch.object(m,'probe',return_value=identity or self.record()['identity']), \
             patch.object(m.os,'access',return_value=accessible):
            return m.validate_record(record,uid,profile,boot)

    def test_valid_runtime_record(self):
        self.assertEqual(self.validate(self.record()),self.record())

    def test_wrong_user_is_rejected(self):
        with self.assertRaises(m.OutputError): self.validate(self.record(),uid=1001)

    def test_wrong_profile_is_rejected(self):
        with self.assertRaises(m.OutputError): self.validate(self.record(),profile='phone')

    def test_wrong_boot_is_rejected(self):
        with self.assertRaises(m.OutputError): self.validate(self.record(),boot='other')

    def test_changed_kernel_identity_is_rejected(self):
        identity=dict(self.record()['identity'],sysfs_ino=999)
        with self.assertRaises(m.OutputError): self.validate(self.record(),identity=identity)

    def test_inaccessible_device_is_rejected(self):
        with self.assertRaises(m.OutputError): self.validate(self.record(),accessible=False)

    def test_uid_and_profile_have_distinct_registry_keys(self):
        self.assertNotEqual(m.record_path(1000,'pad'),m.record_path(1001,'pad'))
        self.assertNotEqual(m.record_path(1000,'pad'),m.record_path(1000,'phone'))
        with self.assertRaises(m.OutputError): m.record_path(1000,'../pad')

    def test_untrusted_record_metadata_is_rejected(self):
        for mode,uid in ((stat.S_IFREG|0o666,0),(stat.S_IFREG|0o644,1000),(stat.S_IFLNK|0o777,0)):
            with self.assertRaises(m.OutputError):
                m.secure_info(types.SimpleNamespace(st_mode=mode,st_uid=uid))

    def setup_home(self,directory):
        home=Path(directory); config=home/'.config/cpyshare-control'; config.mkdir(parents=True)
        (config/'devices.json').write_text(json.dumps({'version':1,'active_device':'pad','devices':[{'id':'pad'}]}))
        return home,config

    def test_prepare_new_profile_has_no_fixed_output(self):
        with tempfile.TemporaryDirectory() as directory:
            home,config=self.setup_home(directory)
            with patch.object(Path,'home',return_value=home): settings=m.prepare('pad')
            self.assertEqual(settings,{'facing':'front','camera_id':'','orientation':'0','preview':False})
            self.assertNotIn('sink',settings)
            self.assertNotIn('output_label',settings)

    def test_prepare_preserves_existing_settings(self):
        with tempfile.TemporaryDirectory() as directory:
            home,config=self.setup_home(directory)
            saved={'version':1,'devices':{'pad':{'orientation':'270','sink':'/dev/video22','preview':False}}}
            path=config/'webcams.json'; path.write_text(json.dumps(saved))
            before=path.read_bytes()
            with patch.object(Path,'home',return_value=home): m.prepare('pad')
            self.assertEqual(path.read_bytes(),before)

    def test_unknown_profile_does_not_create_config(self):
        with tempfile.TemporaryDirectory() as directory:
            home,config=self.setup_home(directory)
            with patch.object(Path,'home',return_value=home):
                with self.assertRaises(m.OutputError): m.prepare('missing')
            self.assertFalse((config/'webcams.json').exists())

    def test_unsupported_config_is_not_overwritten(self):
        with tempfile.TemporaryDirectory() as directory:
            home,config=self.setup_home(directory)
            path=config/'webcams.json'; path.write_text('{"version":99,"devices":{}}')
            with patch.object(Path,'home',return_value=home):
                with self.assertRaises(m.OutputError): m.prepare('pad')
            self.assertEqual(json.loads(path.read_text())['version'],99)


if __name__=='__main__': unittest.main()
