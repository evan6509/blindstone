"""Native guard tests only. No Java, Minecraft, ptrace, or public requests."""
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import unittest

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / 'build/guard-tests'


class NetworkGuard(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        source = ROOT / 'scripts/network_guard.c'
        BUILD.mkdir(parents=True, exist_ok=True)
        cls.temp = tempfile.TemporaryDirectory(dir=BUILD)
        cls.addClassCleanup(cls.temp.cleanup)
        cls.directory = Path(cls.temp.name)
        cls.guard = cls.directory / 'guard.so'
        cls.witness = cls.directory / 'witness.so'
        cls.probe_binary = cls.directory / 'probe'
        common = ['cc', '-Wall', '-Wextra', '-Werror', '-O2']
        compilations = [
            (ROOT / 'tests/network_witness.c', cls.witness, ['-shared', '-fPIC', '-ldl']),
            (ROOT / 'tests/network_probe.c', cls.probe_binary, ['-lresolv']),
        ]
        # With no guard, the witness safely demonstrates RED without a public syscall.
        if source.is_file():
            compilations.append((source, cls.guard, ['-shared', '-fPIC', '-ldl']))
        for source, dest, flags in compilations:
            result = subprocess.run(common + [str(source), '-o', str(dest)] + flags,
                                    cwd=ROOT, capture_output=True, text=True)
            if result.returncode:
                raise AssertionError(f'C compile failed: {source}\n{result.stderr}')

    def probe(self, operation, address='192.0.2.1', port=25467, allowed='127.0.0.1',
              allowed_port=25467, overrides=None):
        log = self.directory / 'denials.log'
        witness = self.directory / 'witness.log'
        log.unlink(missing_ok=True)
        witness.unlink(missing_ok=True)
        preload = f'{self.guard}:{self.witness}' if self.guard.exists() else str(self.witness)
        env = dict(os.environ, LD_PRELOAD=preload,
                   BLINDSTONE_GUARD_ADDRESS=allowed, BLINDSTONE_GUARD_PORT=str(allowed_port),
                   BLINDSTONE_GUARD_LOG=str(log), BLINDSTONE_WITNESS_LOG=str(witness))
        env.update(overrides or {})
        result = subprocess.run([str(self.probe_binary), operation, address, str(port)],
                                env=env, cwd=self.directory, timeout=5,
                                capture_output=True, text=True)
        return result, log.read_text() if log.exists() else '', witness.read_text() if witness.exists() else ''

    def test_nonloopback_connect_is_denied_before_next_function(self):
        result, log, witness = self.probe('connect')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), 'result=-1 errno=1')
        self.assertIn('DENY connect', log)
        self.assertEqual(witness, '', 'A denied connect reached the next libc interposer')

    def test_exact_endpoint_only(self):
        for address, port in [('127.0.0.2', 25467), ('127.0.0.1', 25468),
                              ('::1', 25467), ('::ffff:127.0.0.1', 25467),
                              ('2001:db8::1', 25467)]:
            with self.subTest(address=address, port=port):
                result, log, witness = self.probe('connect', address, port)
                self.assertEqual(result.stdout.strip(), 'result=-1 errno=1')
                self.assertIn('DENY connect', log)
                self.assertEqual(witness, '')

    def test_allowed_local_exchange(self):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
            listener.bind(('127.0.0.1', 0))
            listener.listen(1)
            listener.settimeout(5)
            endpoint = listener.getsockname()
            received = []
            def exchange():
                with listener.accept()[0] as peer:
                    peer.settimeout(5)
                    received.append(peer.recv(4))
                    peer.sendall(b'pong')
            thread = threading.Thread(target=exchange)
            thread.start()
            try:
                result, log, witness = self.probe('exchange', endpoint[0], endpoint[1],
                                                 allowed_port=endpoint[1])
            finally:
                thread.join(timeout=6)
            self.assertFalse(thread.is_alive())
            self.assertEqual(received, [b'ping'])
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), 'exchange=pong')
            self.assertNotIn('DENY', log)
            self.assertEqual(witness.strip(), 'connect')

    def test_dns_is_rejected_without_resolver_call(self):
        for operation in ['dns', 'legacy', 'reverse', 'resquery']:
            with self.subTest(operation=operation):
                result, log, witness = self.probe(operation, 'blindstone.invalid')
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn('blocked=1', result.stdout)
                self.assertIn('DENY', log)
                self.assertEqual(witness, '', 'A DNS request reached the next resolver')

    def test_datagrams_and_nonloopback_bind_are_blocked(self):
        for operation in ['sendto', 'sendmsg', 'sendmmsg', 'bind']:
            with self.subTest(operation=operation):
                result, log, witness = self.probe(operation)
                self.assertEqual(result.stdout.strip(), 'result=-1 errno=1')
                self.assertIn('DENY ' + operation, log)
                self.assertEqual(witness, '')

    def test_alternate_dns_entrypoints_are_blocked(self):
        for operation in ['dns_legacy2', 'dns_legacy_r', 'dns_legacy2_r', 'dns_reverse_r',
                          'dns_nameinfo', 'dns_async', 'dns_search', 'dns_nquery',
                          'dns_nsearch', 'dns_domain', 'dns_ndomain', 'dns_send', 'dns_nsend']:
            with self.subTest(operation=operation):
                result, log, witness = self.probe(operation, 'blindstone.invalid')
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn('blocked=1', result.stdout)
                self.assertIn('DENY', log)
                self.assertEqual(witness, '')

    def test_missing_invalid_scope_or_log_fails_at_load(self):
        for overrides in [dict(BLINDSTONE_GUARD_ADDRESS='localhost'),
                          dict(BLINDSTONE_GUARD_ADDRESS='0.0.0.0'),
                          dict(BLINDSTONE_GUARD_PORT='0'),
                          dict(BLINDSTONE_GUARD_PORT='25467junk'),
                          dict(BLINDSTONE_GUARD_LOG=''),
                          dict(BLINDSTONE_GUARD_LOG=str(self.directory / 'missing/log'))]:
            with self.subTest(overrides=overrides):
                result, _, witness = self.probe('connect', overrides=overrides)
                self.assertEqual(result.returncode, 125)
                self.assertIn('guard configuration refused', result.stderr)
                self.assertEqual(witness, '')


if __name__ == '__main__':
    unittest.main()
