"""SSH file handling and diagnostics, without a server or real credentials."""
import os
from pathlib import Path
import tempfile
import unittest
import vps

class KeyTests(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.key=Path(tmp.name)/'private key'
        self.key.write_text('-----BEGIN OPENSSH PRIVATE KEY-----\nfixture\n')
        self.key.chmod(0o644)

    def test_correct_permissions_only_on_selected_private_key(self):
        before=self.key.read_bytes()
        vps.prepare_identity(str(self.key))
        self.assertEqual(self.key.stat().st_mode & 0o777,0o600)
        self.assertEqual(self.key.read_bytes(),before)
        self.key.chmod(0o400)
        vps.prepare_identity(str(self.key))
        self.assertEqual(self.key.stat().st_mode & 0o777,0o400)

    def test_reject_links_public_keys_and_unrelated_paths(self):
        link=self.key.with_suffix('.link')
        link.symlink_to(self.key)
        for path in (link,self.key.with_suffix('.pub'),self.key.with_suffix('.txt')):
            if path!=link:
                path.write_text('ssh-ed25519 test')
                path.chmod(0o644)
            with self.assertRaises(vps.Problem):vps.prepare_identity(str(path))
            self.assertEqual(path.stat().st_mode&0o777,0o644)
        os.link(self.key,self.key.with_suffix('.alias'))
        with self.assertRaises(vps.Problem):vps.prepare_identity(str(self.key))

    def test_error_does_not_expose_raw_ssh_details(self):
        with self.assertRaises(vps.Problem) as e:
            vps.ssh_failure(255,b'private-host: Permission denied (publickey)')
        self.assertNotIn('private-host',str(e.exception))
        self.assertIn('SSH',str(e.exception))

if __name__=='__main__':unittest.main()
