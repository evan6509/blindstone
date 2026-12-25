"""Child-cwd fixtures and launch policy, without running Minecraft."""
import hashlib
import fcntl
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import types
import unittest
from contextlib import redirect_stderr, redirect_stdout
from unittest.mock import patch
import sys

ROOT = Path(__file__).resolve().parents[1]
SAFE = (b'online-mode=false\nserver-ip=127.0.0.1\nserver-port=25467\n'
        b'use-native-transport=false\nenable-query=false\nenable-rcon=false\n')


class GameTestBoundary(unittest.TestCase):
    def setUp(self):
        for name in ('chmod', 'chown'):
            forbidden = patch.object(os, name, side_effect=AssertionError('No permission changes'))
            forbidden.start()
            self.addCleanup(forbidden.stop)
        previous_umask = os.umask(0o077)
        self.addCleanup(os.umask, previous_umask)
        base = ROOT / 'build/guard-tests'
        base.mkdir(parents=True, exist_ok=True)
        self.temp = tempfile.TemporaryDirectory(prefix='boundary-', dir=base)
        self.addCleanup(self.temp.cleanup)
        self.repo = Path(self.temp.name)
        scripts = self.repo / 'scripts'
        scripts.mkdir()
        for name in ('gametest_config.py', 'gametest_java_boundary.py'):
            mode = 0o700 if name == 'gametest_java_boundary.py' else 0o600
            fd = os.open(scripts / name, os.O_WRONLY | os.O_CREAT | os.O_EXCL, mode)
            with os.fdopen(fd, 'wb') as target:
                target.write((ROOT / 'scripts' / name).read_bytes())
        # Unmodified installed helper; no production CLI/env root option.
        for name in ('settings.gradle', '.gitignore', 'src/main/resources/fabric.mod.json'):
            target = self.repo / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / name, target)
        self.wrapper = scripts / 'gametest_java_boundary.py'
        self.run = self.repo / 'build/gametest'
        self.run.mkdir(parents=True)
        self.properties = self.run / 'server.properties'
        self.properties.write_bytes(SAFE + b'private=SECRET_CONFIG\n')
        self.eula = self.run / 'eula.txt'
        self.eula.write_bytes(b'eula=false\n')
        # Model safe external ancestors by inode only in fixtures; never repair
        # the group-writable real checkout. Preserve every other metadata field.
        ancestors = {(p.stat().st_dev, p.stat().st_ino) for p in self.repo.parents}
        self.metadata_bootstrap = (
            'import os, types\n'
            f'ancestors = {ancestors!r}\n'
            'real_fstat = os.fstat\n'
            'def fixture_fstat(fd):\n'
            '    observed = real_fstat(fd)\n'
            '    if (observed.st_dev, observed.st_ino) in ancestors:\n'
            '        fields = {name: getattr(observed, name) for name in dir(observed) if name.startswith("st_")}\n'
            '        return types.SimpleNamespace(**(fields | {"st_mode": observed.st_mode & ~0o020}))\n'
            '    return observed\n'
            'os.fstat = fixture_fstat\n')
        real_fstat = os.fstat
        def fixture_fstat(fd):
            observed = real_fstat(fd)
            if (observed.st_dev, observed.st_ino) in ancestors:
                fields = {name: getattr(observed, name) for name in dir(observed) if name.startswith('st_')}
                return types.SimpleNamespace(**(fields | {'st_mode': observed.st_mode & ~0o020}))
            return observed
        metadata = patch.object(os, 'fstat', side_effect=fixture_fstat)
        metadata.start()
        self.addCleanup(metadata.stop)
        self.bootstrap = self.repo / 'fixture_endpoint.py'
        self.bootstrap.write_text(
            'import runpy, sys\n' + self.metadata_bootstrap +
            f'sys.path.insert(0, {str(scripts)!r})\n'
            f'runpy.run_path({str(self.wrapper)!r}, run_name="__main__")\n')

    def invoke(self, directory):
        # The actual unmodified wrapper runs under a Python fixture bootstrap
        # supplying safe ancestor metadata. No Gradle or Java executable is run.
        result = subprocess.run([sys.executable, '-B', str(self.bootstrap), '-Dprivate=SECRET_ARG', '-cp',
                                 'SECRET_CLASSPATH', 'net.fabricmc.devlaunchinjector.Main'],
                                cwd=directory, capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 125)
        self.assertNotIn('SECRET', result.stdout + result.stderr)
        self.assertNotIn('Traceback', result.stderr)
        self.assertEqual(self.eula.read_bytes(), b'eula=false\n')
        return result

    def test_child_attests_actual_final_cwd_and_still_refuses_java(self):
        self.assertEqual((self.repo / 'scripts/gametest_config.py').read_bytes(),
                         (ROOT / 'scripts/gametest_config.py').read_bytes())
        original = self.properties.read_bytes()
        result = self.invoke(self.run)
        attestation = json.loads(result.stdout)
        self.assertEqual(attestation['run_directory'], str(self.run))
        self.assertEqual(attestation['properties_path'], str(self.properties))
        self.assertEqual(attestation['sha256'], hashlib.sha256(original).hexdigest())
        self.assertIn('Java startup remains quarantined', result.stderr)
        self.assertEqual(self.properties.read_bytes(), original)

    def test_final_child_directory_overrides_early_planned_directory(self):
        wrong = self.repo / 'build/smoke'
        wrong.mkdir()
        (wrong / 'server.properties').write_bytes(SAFE)
        result = self.invoke(wrong)
        self.assertEqual(result.stdout, '')
        self.assertIn('configuration refused', result.stderr)
        self.assertEqual(self.properties.read_bytes(), SAFE + b'private=SECRET_CONFIG\n')

    def test_child_refuses_final_config_mismatch_without_preparing_it(self):
        original = SAFE.replace(b'25467', b'25565') + b'private=SECRET_CONFIG\n'
        self.properties.write_bytes(original)
        result = self.invoke(self.run)
        self.assertEqual(result.stdout, '')
        self.assertNotIn('Java startup remains quarantined', result.stderr)
        self.assertEqual(result.stderr, 'GameTest configuration refused; paths and unknown values redacted\n')
        self.assertEqual(self.properties.read_bytes(), original)

    def test_copied_unmodified_helper_cannot_retarget_a_foreign_checkout(self):
        # A copied helper does not turn an unrelated project into Blindstone.
        for name, foreign in (
                ('settings.gradle', b"rootProject.name = 'unrelated'\n"),
                ('.gitignore', b'run/\n'),
                ('src/main/resources/fabric.mod.json', b'{"id":"unrelated"}\n'),
                ('src/main/resources/fabric.mod.json', b'{"id":"blindstone","entrypoints":{"main":["unrelated.Main"]}}\n')):
            marker = self.repo / name
            original = marker.read_bytes()
            try:
                marker.write_bytes(foreign)
                with self.subTest(marker=name):
                    result = self.invoke(self.run)
                    self.assertEqual(result.stdout, '')
                    self.assertEqual(result.stderr, 'GameTest configuration refused; paths and unknown values redacted\n')
            finally:
                marker.write_bytes(original)
        self.assertEqual(self.properties.read_bytes(), SAFE + b'private=SECRET_CONFIG\n')

    def test_child_refuses_busy_lock_in_its_final_cwd(self):
        descriptor = os.open(self.run, os.O_RDONLY | os.O_DIRECTORY)
        try:
            fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
            result = self.invoke(self.run)
            self.assertEqual(result.stdout, '')
            self.assertEqual(result.stderr, 'GameTest configuration refused; paths and unknown values redacted\n')
        finally:
            os.close(descriptor)

    def test_child_holds_lock_through_success_output_and_refusal_handoff(self):
        def load(name):
            spec = importlib.util.spec_from_file_location(name, self.repo / 'scripts' / (name + '.py'))
            module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module)
            return module
        config = load('gametest_config')
        with patch.dict(sys.modules, {'gametest_config': config}):
            boundary = load('gametest_java_boundary')
        checked = []
        class LockCheckingOutput(io.StringIO):
            def write(output, text):
                if text:
                    fd = os.open(self.run, os.O_RDONLY | os.O_DIRECTORY)
                    try:
                        with self.assertRaises(BlockingIOError):
                            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                        checked.append(text)
                    finally:
                        os.close(fd)
                return super().write(text)
        output, errors = LockCheckingOutput(), LockCheckingOutput()
        with patch.object(config.Path, 'cwd', return_value=self.run), \
                redirect_stdout(output), redirect_stderr(errors):
            status = boundary.main()
        self.assertEqual(status, 125)
        self.assertEqual(json.loads(output.getvalue())['run_directory'], str(self.run))
        self.assertIn('Java startup remains quarantined', errors.getvalue())
        self.assertTrue(checked)

    def test_boundary_returns_attestation_failure_without_success_output(self):
        spec = importlib.util.spec_from_file_location('fixture_config', ROOT / 'scripts/gametest_config.py')
        config = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(config)
        with patch.dict(sys.modules, {'gametest_config': config}):
            spec = importlib.util.spec_from_file_location('fixture_boundary', self.wrapper)
            boundary = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(boundary)
        output, errors = io.StringIO(), io.StringIO()
        with patch.object(boundary, 'locked_attestation_current_directory',
                          side_effect=config.ConfigError('PRIVATE_FAILURE')), \
                patch.object(boundary, 'refuse', return_value=123) as refusal, \
                redirect_stdout(output), redirect_stderr(errors):
            self.assertEqual(boundary.main(), 123)
        refusal.assert_called_once_with()
        self.assertEqual(output.getvalue(), '')
        self.assertEqual(errors.getvalue(), '')

    def test_shebang_endpoint_refuses_wrong_cwd_without_account_lookup(self):
        result = subprocess.run([str(self.wrapper), '-Dprivate=SECRET_ARG'], cwd=self.repo,
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 125)
        self.assertEqual(result.stdout, '')
        self.assertEqual(result.stderr, 'GameTest configuration refused; paths and unknown values redacted\n')

    def test_launchers_are_pinned_to_the_boundary(self):
        source = (ROOT / 'gradle/gametest-attestation.gradle').read_text()
        self.assertIn("layout.projectDirectory.file('scripts/gametest_java_boundary.py')", source)
        self.assertIn('javaLauncher.disallowChanges()', source)
        self.assertIn('useXvfb.disallowChanges()', source)
        self.assertIn("environment 'BLINDSTONE_TEST_TASK', path", source)


if __name__ == '__main__':
    unittest.main()
