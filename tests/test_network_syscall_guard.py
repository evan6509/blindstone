"""Kernel AF_UNIX regression; no Java, pathname connect, DNS or IP request."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class NetworkSyscallGuard(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        directory = ROOT / 'build/guard-tests'
        directory.mkdir(parents=True, exist_ok=True)
        cls.temp = tempfile.TemporaryDirectory(dir=directory)
        cls.addClassCleanup(cls.temp.cleanup)
        cls.directory = Path(cls.temp.name)
        cls.guard = cls.directory / 'guard.so'
        cls.binary = cls.directory / 'syscall-probe'
        cls.refusal = cls.directory / 'refuse-seccomp.so'
        refusal_source = cls.directory / 'refuse-seccomp.c'
        refusal_source.write_text('''
#define _GNU_SOURCE
#include <errno.h>
#include <sys/syscall.h>
#include <unistd.h>
long syscall(long number, ...) {
    if (number != SYS_seccomp) _exit(126);
    errno = EACCES;
    return -1;
}
''')
        for source, dest, flags in [
            ('scripts/network_guard.c', cls.guard, ['-shared', '-fPIC', '-ldl']),
            ('tests/network_syscall_probe.c', cls.binary, ['-pthread']),
            (refusal_source, cls.refusal, ['-shared', '-fPIC']),
        ]:
            result = subprocess.run(['cc', '-Wall', '-Wextra', '-Werror', '-O2',
                                     str(ROOT / source), '-o', str(dest)] + flags,
                                    env=dict(os.environ, TMPDIR=str(cls.directory)),
                                    capture_output=True, text=True)
            if result.returncode:
                raise AssertionError(result.stderr)

    def probe(self, mode, refuse_install=False):
        log = self.directory / (mode + ('-refused' if refuse_install else '') + '.log')
        preload = str(self.guard)
        if refuse_install:
            preload += ':' + str(self.refusal)
        return subprocess.run([str(self.binary), mode], cwd=self.directory,
                              env=dict(os.environ, LD_PRELOAD=preload,
                                       BLINDSTONE_GUARD_ADDRESS='127.0.0.1',
                                       BLINDSTONE_GUARD_PORT='25467',
                                       BLINDSTONE_GUARD_LOG=str(log)),
                              capture_output=True, text=True, timeout=5)

    def assert_kernel_block(self, mode):
        result = self.probe(mode)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('raw-unix blocked=1', result.stdout)

    def test_direct_unix_sockets_cannot_reach_connect(self):
        for mode in ['stream', 'datagram', 'seqpacket']:
            with self.subTest(mode=mode):
                self.assert_kernel_block(mode)

    def test_new_threads_inherit_kernel_policy(self):
        self.assert_kernel_block('thread')

    def test_exec_without_preload_retains_kernel_policy(self):
        self.assert_kernel_block('exec')

    def test_connected_local_socketpair_exchange_remains_available(self):
        result = self.probe('pair')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), 'socketpair exchange=pong')

    def test_refused_kernel_filter_aborts_before_probe_main(self):
        result = self.probe('stream', refuse_install=True)
        self.assertEqual(result.returncode, 125, result.stdout + result.stderr)
        self.assertIn('guard configuration refused', result.stderr)
        self.assertEqual(result.stdout, '')
        self.assertNotIn('READY', (self.directory / 'stream-refused.log').read_text())


if __name__ == '__main__':
    unittest.main()
