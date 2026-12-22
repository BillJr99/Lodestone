"""signing-setup.sh, without ever making a key: the refusals, the copy steps and the secret upload, with PLACEHOLDER files
(plain text that is not a key) and a fake `gh` that records what it is given.

Run: python3 -m unittest tools/lodestone/tests/test_signing_setup.py
"""
import base64
import os
import stat
import subprocess
import tempfile
import unittest

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
SCRIPT = os.path.join(REPO, "tools/lodestone/signing-setup.sh")
STORE = "lodestone-companion.jks"
PROPS = "signing.properties"
PLACEHOLDER_STORE = b"placeholder bytes, not a key\n"
PLACEHOLDER_PROPS = b"storePassword=placeholder-one\nkeyAlias=lodestone-companion\nkeyPassword=placeholder-one\n"


class SigningSetupTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = os.path.join(self.tmp.name, "folder")
        os.makedirs(self.dir, mode=0o700)
        self.env = dict(os.environ, LODESTONE_SIGNING_DIR=self.dir)

    def tearDown(self):
        self.tmp.cleanup()

    def put_placeholders(self):
        for name, data in ((STORE, PLACEHOLDER_STORE), (PROPS, PLACEHOLDER_PROPS)):
            with open(os.path.join(self.dir, name), "wb") as f:
                f.write(data)

    def run_script(self, *args, env=None):
        return subprocess.run(["bash", SCRIPT, *args], env=env or self.env, capture_output=True, text=True)

    def test_usage_without_a_command(self):
        r = self.run_script()
        self.assertEqual(r.returncode, 2)
        self.assertIn("THE OWNER RUNS THIS", r.stdout)

    def test_create_refuses_when_a_key_is_already_there_and_changes_nothing(self):
        self.put_placeholders()
        r = self.run_script("create")
        self.assertEqual(r.returncode, 1)
        self.assertIn("already exists", r.stderr)
        self.assertEqual(open(os.path.join(self.dir, STORE), "rb").read(), PLACEHOLDER_STORE)
        self.assertEqual(open(os.path.join(self.dir, PROPS), "rb").read(), PLACEHOLDER_PROPS)
        self.assertNotIn("placeholder-one", r.stdout + r.stderr)

    def test_install_local_copies_with_private_modes_and_the_public_fingerprint(self):
        self.put_placeholders()
        with open(os.path.join(self.dir, "cert-sha256.txt"), "w") as f:
            f.write("ab" * 32 + "\n")
        repo = os.path.join(self.tmp.name, "repo")
        os.makedirs(os.path.join(repo, "companion"))
        r = self.run_script("install-local", repo)
        self.assertEqual(r.returncode, 0, r.stderr)
        ks = os.path.join(repo, "keystore")
        self.assertEqual(stat.S_IMODE(os.stat(ks).st_mode), 0o700)
        for name in (STORE, PROPS):
            self.assertEqual(stat.S_IMODE(os.stat(os.path.join(ks, name)).st_mode), 0o600)
        self.assertEqual(open(os.path.join(repo, "companion/SIGNING-CERT-SHA256")).read().strip(), "ab" * 32)
        self.assertNotIn("placeholder-one", r.stdout + r.stderr)

    def test_install_local_needs_a_checkout_and_a_key(self):
        self.assertEqual(self.run_script("install-local", self.tmp.name).returncode, 1)
        self.put_placeholders()
        self.assertEqual(self.run_script("install-local", self.tmp.name).returncode, 1)  # no companion/ folder there

    def test_install_x_prints_steps_without_running_them(self):
        self.put_placeholders()
        env = dict(self.env, LODESTONE_BUILD_HOST="buildhost", LODESTONE_X_REPO="/x/repo")
        r = self.run_script("install-x", env=env)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("scp -p", r.stdout)
        self.assertIn("rerun with: install-x --run", r.stdout)
        self.assertNotIn("placeholder-one", r.stdout)

    def test_create_reads_the_tab_indented_fingerprint_keytool_prints(self):
        bindir = os.path.join(self.tmp.name, "kbin")
        os.makedirs(bindir)
        fake = os.path.join(bindir, "keytool")
        with open(fake, "w") as f:
            f.write('#!/bin/sh\nif [ "$1" = "-genkeypair" ]; then cat >/dev/null; : > "$4"; exit 0; fi\n'
                    'cat >/dev/null\nprintf "Certificate fingerprints:\\n\\t SHA1: AA:BB\\n\\t SHA256: AB:CD:EF:01\\n"\n')
        os.chmod(fake, 0o755)
        d = os.path.join(self.tmp.name, "fresh")
        env = dict(self.env, LODESTONE_SIGNING_DIR=d, PATH=bindir + os.pathsep + os.environ["PATH"])
        r = self.run_script("create", env=env)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(open(os.path.join(d, "cert-sha256.txt")).read().strip(), "abcdef01")

    def test_push_ci_sends_each_secret_on_standard_input_and_prints_none(self):
        self.put_placeholders()
        bindir = os.path.join(self.tmp.name, "bin")
        os.makedirs(bindir)
        log = os.path.join(self.tmp.name, "gh.log")
        fake = os.path.join(bindir, "gh")
        with open(fake, "w") as f:
            f.write('#!/bin/sh\nprintf "ARGS:%s\\n" "$*" >> "$GH_LOG"\nprintf "STDIN:" >> "$GH_LOG"\ncat >> "$GH_LOG"\nprintf "\\n" >> "$GH_LOG"\n')
        os.chmod(fake, 0o755)
        env = dict(self.env, PATH=bindir + os.pathsep + os.environ["PATH"], GH_LOG=log)
        r = self.run_script("push-ci", env=env)
        self.assertEqual(r.returncode, 0, r.stderr)
        text = open(log).read()
        # the secret names are arguments; the values are only ever on standard input
        self.assertIn("ARGS:secret set LODESTONE_KEYSTORE_B64 --repo", text)
        self.assertIn("ARGS:secret set LODESTONE_SIGNING_PROPERTIES --repo", text)
        self.assertIn("STDIN:" + base64.b64encode(PLACEHOLDER_STORE).decode(), text)
        self.assertIn("STDIN:storePassword=placeholder-one", text)
        args_lines = [l for l in text.splitlines() if l.startswith("ARGS:")]
        self.assertFalse([l for l in args_lines if "placeholder" in l])
        self.assertNotIn("placeholder-one", r.stdout + r.stderr)
        self.assertNotIn(base64.b64encode(PLACEHOLDER_STORE).decode(), r.stdout + r.stderr)


if __name__ == "__main__":
    unittest.main()
