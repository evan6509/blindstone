"""Socket-free exact-endpoint conversion tests; never invoke a real resolver."""
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / 'build/guard-tests'


class NetworkResolver(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        BUILD.mkdir(parents=True, exist_ok=True)
        cls.temp = tempfile.TemporaryDirectory(dir=BUILD)
        cls.addClassCleanup(cls.temp.cleanup)
        cls.directory = Path(cls.temp.name)
        cls.guard = cls.directory / 'guard.so'
        cls.witness = cls.directory / 'witness.so'
        cls.binary = cls.directory / 'resolver-probe'
        for source, output, flags in [
            ('scripts/network_guard.c', cls.guard, ['-shared', '-fPIC', '-ldl']),
            ('tests/network_witness.c', cls.witness, ['-shared', '-fPIC', '-ldl']),
            ('tests/network_resolver_probe.c', cls.binary, []),
        ]:
            command = ['cc', '-Wall', '-Wextra', '-Werror', '-O2',
                       str(ROOT / source), '-o', str(output)] + flags
            result = subprocess.run(command, cwd=ROOT, capture_output=True, text=True,
                                    env=dict(os.environ, TMPDIR=str(cls.directory)))
            if result.returncode:
                raise AssertionError(f'C compile failed: {source}\n{result.stderr}')
            print(f'COMPILE {source}: PASS (-Wall -Wextra -Werror -O2)', flush=True)

    def probe(self, mode, address='127.0.0.1', service='25467',
              allowed='127.0.0.1', allowed_port=25467):
        log = self.directory / 'guard.log'
        witness = self.directory / 'witness.log'
        log.unlink(missing_ok=True)
        witness.unlink(missing_ok=True)
        env = dict(os.environ, LD_PRELOAD=f'{self.guard}:{self.witness}',
                   BLINDSTONE_GUARD_ADDRESS=allowed, BLINDSTONE_GUARD_PORT=str(allowed_port),
                   BLINDSTONE_GUARD_LOG=str(log), BLINDSTONE_WITNESS_LOG=str(witness))
        result = subprocess.run([str(self.binary), mode, address, service], env=env,
                                cwd=self.directory, timeout=5, capture_output=True, text=True)
        if result.returncode == 77:
            raise AssertionError(result.stderr)  # Socket tripwire: stop this test run.
        return result, log.read_text(), witness.read_text() if witness.exists() else ''

    def assert_numeric(self, allowed, family):
        for mode in ['default', 'null-hints', 'numeric', 'tcp', 'canonical']:
            with self.subTest(mode=mode):
                result, log, witness = self.probe(mode, allowed, allowed=allowed)
                self.assertEqual(witness, '', 'Numeric conversion delegated to the next resolver')
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout.strip(),
                                 f'family={family} address={allowed} port=25467 '
                                 'socktype=SOCK_STREAM protocol=IPPROTO_TCP results=1 freed=2')
                self.assertNotIn('DENY', log)

    def test_numeric_ipv4_is_synthesized_without_next_resolver(self):
        self.assert_numeric('127.0.0.1', 'AF_INET')

    def test_numeric_ipv6_is_synthesized_without_next_resolver(self):
        try:
            socket.inet_pton(socket.AF_INET6, '::1')
        except (AttributeError, OSError):
            self.skipTest('Host lacks IPv6 numeric conversion; no socket was opened')
        self.assert_numeric('::1', 'AF_INET6')

    def assert_rejected(self, mode, address='127.0.0.1', service='25467', allowed='127.0.0.1'):
        result, log, witness = self.probe(mode, address, service, allowed=allowed)
        self.assertEqual(witness, '', 'Rejected conversion delegated to the next resolver')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), 'rejected=1 result=null')
        self.assertIn('DENY getaddrinfo', log)

    def test_incompatible_hints_are_rejected_without_next_resolver(self):
        for mode in ['other-family', 'unix-family', 'datagram', 'raw', 'udp',
                     'addrconfig', 'v4mapped', 'all', 'unknown-flag',
                     'addrlen', 'addr', 'canonname', 'next']:
            with self.subTest(mode=mode):
                self.assert_rejected(mode)

    def test_every_other_host_and_service_is_rejected_without_next_resolver(self):
        for address, service in [
            ('127.0.0.2', '25467'), ('192.0.2.1', '25467'), ('::1', '25467'),
            ('::ffff:127.0.0.1', '25467'), ('localhost', '25467'),
            ('blindstone.invalid', '25467'), ('127.1', '25467'),
            ('127.0.0.1', '25468'), ('127.0.0.1', '025467'),
            ('127.0.0.1', 'http'), ('127.0.0.1', ''), ('', '25467'),
        ]:
            with self.subTest(address=address, service=service):
                self.assert_rejected('deny', address, service)
        for mode in ['null-node', 'null-service', 'null-result']:
            with self.subTest(mode=mode):
                self.assert_rejected(mode)


if __name__ == '__main__':
    unittest.main(failfast=True)
