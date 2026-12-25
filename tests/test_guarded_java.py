"""Synthetic audit records for the guarded Java runner. No live network required."""
import contextlib
import io
from pathlib import Path
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
try:
    import guarded_java
    from gametest_java_boundary import valid_launch
finally:
    sys.path.pop(0)


class GuardedJavaTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.folder = Path(directory.name)
        self.log = self.folder / 'guard.log'
        self.log.write_text('READY seccomp-af-unix-socket pid=123\nREADY guard pid=123\n')
        self.root = self.folder / 'trace.123'
        self.root.write_text('execve("/opt/java/bin/java", [], []) = 0\n'
                             'seccomp(SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_TSYNC, {}) = 0\n')
        self.child = self.folder / 'trace.124'
        address = '{sa_family=AF_INET, sin_port=htons(25467), sin_addr=inet_addr("127.0.0.1")}'
        self.child.write_text(f'bind(1, {address}, 16) = 0\nlisten(1, 128) = 0\n'
                              f'connect(2, {address}, 16) = -1 EINPROGRESS (Operation now in progress)\n')

    def check(self):
        with contextlib.redirect_stdout(io.StringIO()):
            guarded_java.audit(self.folder, 25467, require_bind=True, require_connect=True)

    def test_positive_loopback_control(self):
        self.check()

    def test_reject_unexpected_network_activity_in_any_thread(self):
        for line in ('connect(3, {sa_family=AF_UNIX}, 2) = -1 EACCES',
                     'bind(4, {sa_family=AF_INET, sin_port=htons(25468)}, 16) = 0',
                     'sendto(4, "", 0, 0, NULL, 0) = 0', 'sendmsg(1, {}, 0) = 0', 'sendmmsg(1, [], 0, 0) = 0'):
            with self.subTest(line=line), self.assertRaises(ValueError):
                (self.folder / 'trace.125').write_text(line + '\n')
                self.check()

    def test_fail_on_incomplete_evidence(self):
        for file in (self.log, self.root, self.child):
            original = file.read_text()
            file.write_text('')
            with self.subTest(file=file), self.assertRaises(ValueError):
                self.check()
            file.write_text(original)

    def test_fail_on_guard_denial(self):
        self.log.write_text(self.log.read_text() + 'DENY connect pid=123\n')
        with self.assertRaises(ValueError):
            self.check()

    def test_exact_child_arguments(self):
        args = ['-Dblindstone.development=true', '-Dfabric-api.gametest',
                f'-Dfabric-api.gametest.report-file={ROOT}/build/gametest-results.xml',
                f'-Dfabric.dli.config={ROOT}/.gradle/loom-cache/launch.cfg',
                '-Dfabric.dli.env=server', '-Dfabric.dli.main=net.fabricmc.loader.impl.launch.knot.KnotServer',
                f'@{ROOT}/build/loom-cache/argFiles/runGametest',
                '--sun-misc-unsafe-memory-access=allow', '--enable-native-access=ALL-UNNAMED',
                '-Dfile.encoding=UTF-8', 'net.fabricmc.devlaunchinjector.Main', 'nogui']
        self.assertTrue(valid_launch(ROOT, ':runGametest', args))
        self.assertFalse(valid_launch(ROOT, ':runSmoke', args))
        for bad in [args[1:], args[:-1], ['-Dblindstone.development=false'] + args,
                    args + ['--port', '1'], ['@other'] + args, ['-jar', 'other.jar'] + args]:
            self.assertFalse(valid_launch(ROOT, ':runGametest', bad))
        metadata = ['-cp', str(ROOT / 'build/classes/java/admission') + ':libs',
                    'com.evanchubbuck.blindstone.admission.AdmissionMetadata',
                    str(ROOT / 'build/admission-metadata.json')]
        self.assertTrue(valid_launch(ROOT, ':prepareAdmission', metadata))
        self.assertFalse(valid_launch(ROOT, ':prepareAdmission', args + metadata))
