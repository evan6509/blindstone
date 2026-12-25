"""Configuration-only fixtures: no real GameTest directory, Java or sockets."""
from contextlib import contextmanager, redirect_stderr, redirect_stdout
import hashlib
import fcntl
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import types
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
EXPECTED = {
    'online-mode': 'false',
    'server-ip': '127.0.0.1',
    'server-port': '25467',
    'use-native-transport': 'false',
    'enable-query': 'false',
    'enable-rcon': 'false',
}
SAFE = ''.join(f'{key}={value}\n' for key, value in EXPECTED.items()).encode()


class GameTestConfiguration(unittest.TestCase):
    def setUp(self):
        for name in ('chmod', 'chown'):
            forbidden = patch.object(os, name, side_effect=AssertionError('No permission changes'))
            forbidden.start()
            self.addCleanup(forbidden.stop)
        previous_umask = os.umask(0o077)
        self.addCleanup(os.umask, previous_umask)
        spec = importlib.util.spec_from_file_location('gametest_config', ROOT / 'scripts/gametest_config.py')
        self.guard = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.guard)
        fixture_base = ROOT / 'build/guard-tests'
        fixture_base.mkdir(parents=True, exist_ok=True)
        self.temp = tempfile.TemporaryDirectory(prefix='config-', dir=fixture_base)
        self.addCleanup(self.temp.cleanup)
        self.repo = Path(self.temp.name)
        for name in ('settings.gradle', '.gitignore', 'src/main/resources/fabric.mod.json',
                     'scripts/gametest_config.py'):
            target = self.repo / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / name, target)
        self.run = self.repo / 'build/gametest'
        self.run.mkdir(parents=True)
        # Only external fixture ancestors get synthetic safe modes. The real
        # checkout is group-writable and production must refuse it unchanged.
        ancestors = {(p.stat().st_dev, p.stat().st_ino) for p in self.repo.parents}
        real_fstat = os.fstat
        def fixture_fstat(fd):
            observed = real_fstat(fd)
            if (observed.st_dev, observed.st_ino) in ancestors:
                fields = {name: getattr(observed, name) for name in dir(observed) if name.startswith('st_')}
                return types.SimpleNamespace(**(fields | {'st_mode': observed.st_mode & ~0o020}))
            return observed
        metadata = patch.object(self.guard.os, 'fstat', side_effect=fixture_fstat)
        metadata.start()
        self.addCleanup(metadata.stop)
        self.properties = self.run / 'server.properties'
        self.eula = self.run / 'eula.txt'
        self.eula.write_bytes(b'eula=false\n')
        # Location is the only root authority; the helper source is unmodified.
        source = patch.object(self.guard, '__file__', str(self.repo / 'scripts/gametest_config.py'))
        source.start()
        self.addCleanup(source.stop)
        # Complete offline account fixtures, independent of host NSS providers.
        real_read_text = Path.read_text
        self.accounts = {
            '/etc/nsswitch.conf': 'passwd: files\ngroup: files\n',
            '/etc/passwd': f'fixture:x:{os.geteuid()}:{os.getegid()}::/:/bin/false\n',
            '/etc/group': f'fixture:x:{os.getegid()}:\n',
            '/etc/gshadow': 'fixture:!::\n',
        }
        self.account_reads = []
        def account_text(path, *args, **kwargs):
            if str(path) in self.accounts:
                self.account_reads.append(str(path))
                value = self.accounts[str(path)]
                if isinstance(value, Exception):
                    raise value
                return value
            if str(path).startswith('/etc/'):
                raise AssertionError('Unexpected system database access')
            return real_read_text(path, *args, **kwargs)
        accounts = patch.object(Path, 'read_text', account_text)
        accounts.start()
        self.addCleanup(accounts.stop)
        self.addCleanup(lambda: self.assertEqual(self.eula.read_bytes(), b'eula=false\n'))

    def prepare(self, directory=None, properties=None):
        return self.guard.prepare(directory or self.run, properties or self.properties)

    def attest(self, directory=None, properties=None):
        return self.guard.attest(directory or self.run, properties or self.properties)

    @contextmanager
    def mode_bits(self, target, bits):
        """Inject unsafe descriptor metadata without changing any permissions."""
        metadata = target.stat()
        real_fstat = os.fstat
        real_stat = os.stat
        def writable(observed):
            if (observed.st_dev, observed.st_ino) == (metadata.st_dev, metadata.st_ino):
                fields = {name: getattr(observed, name) for name in dir(observed) if name.startswith('st_')}
                return types.SimpleNamespace(**(fields | {'st_mode': observed.st_mode | bits}))
            return observed
        # The fd and entry views must agree so identity checks cannot mask a
        # missing permission refusal in the old helper.
        def writable_fstat(fd):
            return writable(real_fstat(fd))
        def writable_stat(path, *args, **kwargs):
            return writable(real_stat(path, *args, **kwargs))
        with patch.object(self.guard.os, 'fstat', side_effect=writable_fstat), \
                patch.object(self.guard.os, 'stat', side_effect=writable_stat):
            yield

    def test_writer_creates_only_exact_allowlisted_configuration(self):
        result = self.prepare()
        self.assertEqual(self.properties.read_bytes(), SAFE)
        self.assertEqual(result['settings'], EXPECTED)
        self.assertEqual(set(p.name for p in self.run.iterdir()), {'server.properties', 'eula.txt'})

    def test_mismatches_and_missing_keys_fail_closed_without_writing(self):
        for key in EXPECTED:
            for replacement in ('UNSAFE_SECRET_VALUE', None):
                with self.subTest(key=key, replacement=replacement is None):
                    settings = dict(EXPECTED)
                    if replacement is None:
                        del settings[key]
                    else:
                        settings[key] = replacement
                    data = ''.join(f'{k}={v}\n' for k, v in settings.items()).encode()
                    self.properties.write_bytes(data)
                    with self.assertRaises(self.guard.ConfigError) as caught:
                        self.attest()
                    self.assertNotIn('UNSAFE_SECRET_VALUE', str(caught.exception))
                    self.assertEqual(self.properties.read_bytes(), data)

    def test_missing_file_refuses_attestation(self):
        with self.assertRaises(self.guard.ConfigError):
            self.attest()
        self.assertFalse(self.properties.exists())

    def test_writer_preserves_unknown_secrets_comments_and_bytes(self):
        unknown = (b'# secret comment: DO_NOT_PRINT\r\n'
                   b'rcon.password=SECRET_RCON_PASSWORD\r\n'
                   b'custom.token : SECRET_TOKEN\\\r\n\tSECOND_SECRET_LINE\r\n'
                   b'custom.escaped\\=key=SECRET_OTHER\r\n'
                   b'motd=\xff\xfe opaque bytes\r\n')
        self.properties.write_bytes(b'online-mode=true\n' + unknown + b'server-ip=\n')
        output = io.StringIO()
        with redirect_stdout(output), redirect_stderr(output):
            prepared = self.prepare()
            attested = self.attest()
        self.assertEqual(self.properties.read_bytes(), unknown + SAFE)
        self.assertEqual(prepared, attested)
        self.assertEqual(output.getvalue(), '')
        self.assertNotIn('SECRET', json.dumps(attested))
        self.assertNotIn('custom.', json.dumps(attested))
        self.assertNotIn('rcon.password', json.dumps(attested))

    def test_writer_understands_java_property_escapes_continuations_and_duplicates(self):
        self.properties.write_bytes(
            b'  online\\-mode : true\r\n'
            b'server-\\\n  ip=0.0.0.0\n'
            b'\\u0073erver-port=25565\n'
            b'enable-query=true\n'
            b'enable-rcon=true\n'
            b'use-native-transport=true\n'
            b'online-mode=true\n'
            b'! untouched comment\n'
        )
        self.prepare()
        self.assertEqual(self.properties.read_bytes(), b'! untouched comment\n' + SAFE)
        self.assertEqual(self.attest()['settings'], EXPECTED)

    def test_attestor_interprets_escaped_values_as_java_properties(self):
        self.properties.write_bytes(SAFE.replace(b'online-mode=false', b'online-mode=fa\\u006cse'))
        self.assertEqual(self.attest()['settings'], EXPECTED)

    def test_empty_continuation_before_comment_cannot_hide_a_final_override(self):
        # JDK 25 Properties.LineReader treats this # line as a comment because
        # the continued logical line is still empty; the next override is real.
        original = SAFE + b'\\\n# comment ending in slash\\\nonline-mode=true\n'
        self.properties.write_bytes(original)
        with self.assertRaises(self.guard.ConfigError):
            self.attest()
        self.prepare()
        self.assertEqual(self.attest()['settings'], EXPECTED)
        self.assertNotIn(b'online-mode=true', self.properties.read_bytes())

    def test_formfeed_is_whitespace_rather_than_a_natural_line_break(self):
        original = SAFE + b'unknown=SECRET\fenable-rcon=true\n'
        self.properties.write_bytes(original)
        self.assertEqual(self.attest()['settings'], EXPECTED)
        self.prepare()
        self.assertIn(b'unknown=SECRET\fenable-rcon=true\n', self.properties.read_bytes())

    def test_oversized_prepared_output_refuses_before_replacing_original(self):
        original = b'private=' + b'x' * (self.guard.MAX_BYTES - len(b'private='))
        self.properties.write_bytes(original)
        with self.assertRaises(self.guard.ConfigError):
            self.prepare()
        self.assertEqual(self.properties.read_bytes(), original)

    def test_duplicate_protected_keys_refuse_even_when_last_value_is_safe(self):
        for prefix in (b'online-mode=true\n', b'online-mode=false\n', b'\\u006fnline-mode=true\n'):
            with self.subTest(prefix=prefix):
                self.properties.write_bytes(prefix + SAFE)
                with self.assertRaises(self.guard.ConfigError):
                    self.attest()

    def test_wrong_directory_or_property_path_never_writes(self):
        self.properties.write_bytes(SAFE)
        other = self.repo / 'build/smoke'
        other.mkdir()
        ordinary = other / 'server.properties'
        ordinary.write_bytes(b'PRIVATE_ORDINARY_CONFIG')
        cases = [(other, ordinary), (other, self.properties), (self.run, ordinary),
                 (self.run, self.eula), (self.run, self.run / 'sub/../server.properties')]
        for operation in (self.prepare, self.attest):
            for directory, properties in cases:
                with self.subTest(operation=operation.__name__, case=cases.index((directory, properties))):
                    with self.assertRaises(self.guard.ConfigError):
                        operation(directory, properties)
        self.assertEqual(ordinary.read_bytes(), b'PRIVATE_ORDINARY_CONFIG')
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_symlink_directory_file_and_hardlink_refuse(self):
        outside = self.repo / 'ordinary.properties'
        outside.write_bytes(b'PRIVATE_OUTSIDE_CONFIG')
        self.properties.symlink_to(outside)
        for operation in (self.prepare, self.attest):
            with self.assertRaises(self.guard.ConfigError):
                operation()
        self.properties.unlink()
        os.link(outside, self.properties)
        for operation in (self.prepare, self.attest):
            with self.assertRaises(self.guard.ConfigError):
                operation()
        self.properties.unlink()
        saved = self.run.with_name('saved')
        self.run.rename(saved)
        self.run.symlink_to(saved, target_is_directory=True)
        try:
            for operation in (self.prepare, self.attest):
                with self.assertRaises(self.guard.ConfigError):
                    operation()
        finally:
            self.run.unlink()
            saved.rename(self.run)
        self.assertEqual(outside.read_bytes(), b'PRIVATE_OUTSIDE_CONFIG')

    def test_build_directory_symlink_refuses(self):
        build = self.repo / 'build'
        saved = self.repo / 'saved-build'
        build.rename(saved)
        build.symlink_to(saved, target_is_directory=True)
        try:
            with self.assertRaises(self.guard.ConfigError):
                self.prepare()
        finally:
            build.unlink()
            saved.rename(build)

    def test_non_regular_property_file_refuses(self):
        self.properties.mkdir()
        for operation in (self.prepare, self.attest):
            with self.assertRaises(self.guard.ConfigError):
                operation()

    def test_malformed_properties_refuse_without_partial_rewrite_or_secrets(self):
        for data in (b'unknown=SECRET\\u12xx\n', b'unknown=SECRET\\', b'unknown=SECRET\x00\n'):
            self.properties.write_bytes(data)
            with self.assertRaises(self.guard.ConfigError) as caught:
                self.prepare()
            self.assertNotIn('SECRET', str(caught.exception))
            self.assertEqual(self.properties.read_bytes(), data)

    def test_writer_handles_unknown_final_line_without_newline_and_is_idempotent(self):
        self.properties.write_bytes(b'private=SECRET')
        self.prepare()
        self.assertEqual(self.properties.read_bytes(), b'private=SECRET\n' + SAFE)
        before = self.properties.stat()
        self.prepare()
        after = self.properties.stat()
        self.assertEqual((before.st_ino, before.st_mtime_ns), (after.st_ino, after.st_mtime_ns))

    def test_atomic_replace_failure_preserves_original_and_removes_temporary(self):
        original = b'private=SECRET\nonline-mode=true\n'
        self.properties.write_bytes(original)
        with patch.object(self.guard.os, 'replace', side_effect=OSError('SECRET_OS_ERROR')):
            with self.assertRaises(self.guard.ConfigError) as caught:
                self.prepare()
        self.assertNotIn('SECRET', str(caught.exception))
        self.assertEqual(self.properties.read_bytes(), original)
        self.assertEqual({p.name for p in self.run.iterdir()}, {'server.properties', 'eula.txt'})

    def test_attestation_reads_current_bytes_and_hash_each_time(self):
        self.prepare()
        first = self.attest()
        self.assertEqual(first['sha256'], hashlib.sha256(self.properties.read_bytes()).hexdigest())
        self.properties.write_bytes(SAFE + b'private=SECRET\n')
        second = self.attest()
        self.assertNotEqual(first['sha256'], second['sha256'])
        self.properties.write_bytes(SAFE.replace(b'server-port=25467', b'server-port=25565'))
        with self.assertRaises(self.guard.ConfigError):
            self.attest()

    def test_attestation_uses_final_actual_cwd_instead_of_an_early_directory(self):
        self.prepare()
        other = self.repo / 'build/smoke'
        other.mkdir()
        early_directory = self.run
        with patch.object(self.guard.Path, 'cwd', return_value=other):
            with self.assertRaises(self.guard.ConfigError):
                self.guard.attest_current_directory()
        with patch.object(self.guard.Path, 'cwd', return_value=early_directory):
            result = self.guard.attest_current_directory()
        self.assertEqual(result['run_directory'], str(self.run.resolve()))
        self.assertEqual(result['properties_path'], str(self.properties.resolve()))

    def test_cli_outputs_only_allowlisted_values_and_integrity_metadata(self):
        self.properties.write_bytes(SAFE + b'private=SECRET\n')
        output, errors = io.StringIO(), io.StringIO()
        with patch.object(self.guard.Path, 'cwd', return_value=self.run), redirect_stdout(output), redirect_stderr(errors):
            status = self.guard.main(['attest'])
        self.assertEqual(status, 0)
        self.assertEqual(errors.getvalue(), '')
        result = json.loads(output.getvalue())
        self.assertEqual(set(result), {'run_directory', 'properties_path', 'sha256', 'settings'})
        self.assertEqual(result['settings'], EXPECTED)
        self.assertNotIn('SECRET', output.getvalue())

    def test_cli_refusals_redact_paths_values_and_unknown_arguments(self):
        self.properties.write_bytes(SAFE.replace(b'25467', b'SECRET'))
        for args in (['attest'], ['SECRET_ARGUMENT'], ['prepare', '--repository=SECRET_PATH']):
            output, errors = io.StringIO(), io.StringIO()
            with patch.object(self.guard.Path, 'cwd', return_value=self.run), redirect_stdout(output), redirect_stderr(errors):
                status = self.guard.main(args)
            self.assertEqual(status, 125)
            self.assertEqual(output.getvalue(), '')
            self.assertNotIn('SECRET', errors.getvalue())
            self.assertNotIn('Traceback', errors.getvalue())

    def test_foreign_project_markers_refuse_without_writing(self):
        original = b'private=SECRET\nonline-mode=true\n'
        self.properties.write_bytes(original)
        for name, foreign in (('settings.gradle', b"rootProject.name = 'foreign'\n"),
                              ('.gitignore', b'run/\n'),
                              ('src/main/resources/fabric.mod.json', b'{"id":"foreign"}\n')):
            target = self.repo / name
            saved = target.read_bytes()
            try:
                target.write_bytes(foreign)
                for operation in (self.prepare, self.attest):
                    with self.subTest(marker=name, operation=operation.__name__):
                        with self.assertRaises(self.guard.ConfigError):
                            operation()
                self.assertEqual(self.properties.read_bytes(), original)
            finally:
                target.write_bytes(saved)

    def test_malformed_root_and_ancestor_targets_refuse(self):
        self.properties.write_bytes(SAFE)
        for source in ('scripts/gametest_config.py', '//scripts/gametest_config.py',
                       str(self.repo / 'scripts/../scripts/gametest_config.py'),
                       str(self.repo / 'elsewhere/gametest_config.py')):
            with self.subTest(case=source.startswith('/')), patch.object(self.guard, '__file__', source):
                with self.assertRaises(self.guard.ConfigError):
                    self.prepare()
        for directory in (Path('/'), self.repo, self.repo / 'build'):
            with self.assertRaises(self.guard.ConfigError):
                self.guard.prepare(directory, directory / 'server.properties')
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_world_writable_tree_and_file_refuse(self):
        self.properties.write_bytes(SAFE)
        for target in (self.repo, self.repo / 'build', self.run, self.properties):
            with self.mode_bits(target, 0o002):
                for operation in (self.prepare, self.attest):
                    with self.subTest(target=target.name, operation=operation.__name__):
                        with self.assertRaises(self.guard.ConfigError):
                            operation()
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_single_account_primary_group_still_refuses_group_write_without_permission_repair(self):
        self.properties.write_bytes(SAFE)
        targets = (self.repo, self.repo / 'build', self.run, self.properties,
                   self.repo / 'src', self.repo / 'src/main', self.repo / 'src/main/resources',
                   self.repo / 'scripts', self.repo / 'settings.gradle', self.repo / '.gitignore',
                   self.repo / 'src/main/resources/fabric.mod.json',
                   self.repo / 'scripts/gametest_config.py')
        before = [(p.stat().st_mode, p.stat().st_uid, p.stat().st_gid,
                   p.stat().st_mtime_ns, p.stat().st_ino) for p in targets]
        for target in targets:
            observed = target.stat()
            fields = {name: getattr(observed, name) for name in dir(observed) if name.startswith('st_')}
            with self.subTest(target=str(target.relative_to(self.repo)), check='metadata'):
                with self.assertRaises(self.guard.ConfigError):
                    self.guard._private(types.SimpleNamespace(**(fields | {'st_mode': observed.st_mode | 0o020})),
                                        directory=target.is_dir())
            with self.mode_bits(target, 0o020):
                for operation in (self.prepare, self.attest):
                    with self.subTest(target=str(target.relative_to(self.repo)), operation=operation.__name__):
                        with self.assertRaises(self.guard.ConfigError):
                            operation()
        self.assertEqual(self.account_reads, [])
        self.assertEqual(before, [(p.stat().st_mode, p.stat().st_uid, p.stat().st_gid,
                                   p.stat().st_mtime_ns, p.stat().st_ino) for p in targets])
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_gshadow_members_or_passwords_cannot_authorize_group_write(self):
        self.properties.write_bytes(SAFE)
        # passwd/group still suggest a sole member; gshadow may disagree or be
        # inaccessible. These are synthetic strings, never the real database.
        for shadow in ('fixture:!::another\n', 'fixture:!:another:\n',
                       'fixture:SYNTHETIC_PASSWORD_HASH::\n', '', 'malformed\n',
                       OSError('PRIVATE_GSHADOW_ERROR')):
            self.accounts['/etc/gshadow'] = shadow
            with self.mode_bits(self.properties, 0o020):
                for operation in (self.prepare, self.attest):
                    with self.subTest(case=str(shadow), operation=operation.__name__):
                        with self.assertRaises(self.guard.ConfigError):
                            operation()
        self.assertEqual(self.account_reads, [])
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_private_paths_need_no_account_database_authority(self):
        self.properties.write_bytes(SAFE)
        with patch.object(Path, 'read_text', side_effect=AssertionError('No account database reads')):
            self.assertEqual(self.prepare()['settings'], EXPECTED)
            self.assertEqual(self.attest()['settings'], EXPECTED)

    def test_other_primary_or_supplementary_account_and_unknown_membership_refuse(self):
        self.properties.write_bytes(SAFE)
        saved = dict(self.accounts)
        cases = (
            {'/etc/group': f'fixture:x:{os.getegid()}:another\n'},
            {'/etc/passwd': saved['/etc/passwd'] + f'another:x:{os.geteuid() + 1}:{os.getegid()}::/:/bin/false\n'},
            {'/etc/group': ''},
            {'/etc/passwd': ''},
            {'/etc/group': 'malformed\n'},
            {'/etc/passwd': 'malformed\n'},
            {'/etc/nsswitch.conf': 'passwd: files sss\ngroup: files\n'},
            {'/etc/nsswitch.conf': 'passwd: files\ngroup: files systemd\n'},
            {'/etc/nsswitch.conf': 'passwd: files\ngroup: files\ninitgroups: sss\n'},
        )
        for index, changes in enumerate(cases):
            self.accounts.clear()
            self.accounts.update(saved | changes)
            for operation in (self.prepare, self.attest):
                with self.subTest(case=index, operation=operation.__name__), self.mode_bits(self.properties, 0o020):
                    with self.assertRaises(self.guard.ConfigError):
                        operation()
        self.accounts.clear()
        self.accounts.update(saved)
        with self.mode_bits(self.properties, 0o020), \
                patch.object(Path, 'read_text', side_effect=OSError('PRIVATE_ACCOUNT_ERROR')):
            with self.assertRaises(self.guard.ConfigError) as caught:
                self.attest()
        self.assertNotIn('PRIVATE', str(caught.exception))
        self.assertEqual(self.account_reads, [])
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_foreign_group_refuses_even_without_group_write(self):
        self.properties.write_bytes(SAFE)
        real_fstat = os.fstat
        for target in (self.repo, self.repo / 'build', self.run, self.properties):
            inode = target.stat().st_ino
            def foreign_group(fd):
                observed = real_fstat(fd)
                if observed.st_ino == inode:
                    fields = {name: getattr(observed, name) for name in dir(observed) if name.startswith('st_')}
                    fields['st_gid'] = os.getegid() + 1
                    return types.SimpleNamespace(**fields)
                return observed
            observed = target.stat()
            fields = {name: getattr(observed, name) for name in dir(observed) if name.startswith('st_')}
            fields['st_gid'] = os.getegid() + 1
            with self.subTest(target=target.name, check='metadata'):
                with self.assertRaises(self.guard.ConfigError):
                    self.guard._private(types.SimpleNamespace(**fields), directory=target.is_dir())
            for operation in (self.prepare, self.attest):
                with self.subTest(target=target.name, operation=operation.__name__), \
                        patch.object(self.guard.os, 'fstat', side_effect=foreign_group):
                    with self.assertRaises(self.guard.ConfigError):
                        operation()
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_effective_identity_is_used_instead_of_real_identity(self):
        self.properties.write_bytes(SAFE)
        with patch.object(self.guard.os, 'getuid', return_value=os.geteuid() + 1), \
                patch.object(self.guard.os, 'getgid', return_value=os.getegid() + 1):
            self.guard._private(self.properties.stat())
            self.assertEqual(self.attest()['settings'], EXPECTED)

    def test_untrusted_ancestor_owner_group_or_write_mode_refuses(self):
        self.properties.write_bytes(SAFE)
        ancestor = self.repo.parent.stat()
        real_fstat = os.fstat
        root_owner = Path('/').stat().st_uid
        foreign_uid = max(os.geteuid(), root_owner) + 1
        for changes in ({'st_uid': foreign_uid}, {'st_gid': os.getegid() + 1},
                        {'st_mode': ancestor.st_mode | 0o002},
                        {'st_mode': (ancestor.st_mode & ~0o002) | 0o020}):
            def untrusted(fd):
                observed = real_fstat(fd)
                if (observed.st_dev, observed.st_ino) == (ancestor.st_dev, ancestor.st_ino):
                    fields = {name: getattr(observed, name) for name in dir(observed) if name.startswith('st_')}
                    return types.SimpleNamespace(**(fields | changes))
                return observed
            for operation in (self.prepare, self.attest):
                with self.subTest(fields=list(changes), operation=operation.__name__), \
                        patch.object(self.guard.os, 'fstat', side_effect=untrusted):
                    with self.assertRaises(self.guard.ConfigError):
                        operation()
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_unmodified_helper_relocation_uses_markers_and_ignores_environment_root(self):
        # __file__ stands for an installed copy, with no source root pin patched.
        self.properties.write_bytes(SAFE)
        with patch.dict(os.environ, {'REPOSITORY': '/unrelated', 'GAMETEST_ROOT': '/unrelated'}):
            self.assertEqual(self.attest()['settings'], EXPECTED)
        marker = self.repo / 'settings.gradle'
        marker.write_bytes(b"// rootProject.name = 'blindstone'\nrootProject.name = 'foreign'\n")
        with self.assertRaises(self.guard.ConfigError):
            self.prepare()
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_foreign_owner_tree_and_file_refuse(self):
        self.properties.write_bytes(SAFE)
        real_fstat = os.fstat
        for target in (self.repo, self.repo / 'build', self.run, self.properties):
            inode = target.stat().st_ino
            def foreign_owner(fd):
                observed = real_fstat(fd)
                if observed.st_ino == inode:
                    fields = {name: getattr(observed, name) for name in dir(observed) if name.startswith('st_')}
                    fields['st_uid'] = os.getuid() + 1
                    return types.SimpleNamespace(**fields)
                return observed
            for operation in (self.prepare, self.attest):
                with self.subTest(target=target.name, operation=operation.__name__), \
                        patch.object(self.guard.os, 'fstat', side_effect=foreign_owner):
                    with self.assertRaises(self.guard.ConfigError):
                        operation()
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_busy_run_lock_refuses_both_operations(self):
        self.properties.write_bytes(SAFE)
        descriptor = os.open(self.run, os.O_RDONLY | os.O_DIRECTORY)
        try:
            fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
            for operation in (self.prepare, self.attest):
                with self.subTest(operation=operation.__name__):
                    with self.assertRaises(self.guard.ConfigError):
                        operation()
        finally:
            os.close(descriptor)
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_lock_failure_is_redacted_and_does_not_write(self):
        self.properties.write_bytes(SAFE)
        with patch.object(fcntl, 'flock', side_effect=OSError('SECRET_LOCK_PATH')):
            with self.assertRaises(self.guard.ConfigError) as caught:
                self.prepare()
        self.assertNotIn('SECRET', str(caught.exception))
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_read_refuses_when_entry_is_replaced_after_open(self):
        self.properties.write_bytes(SAFE)
        original_inode = self.properties.stat().st_ino
        replacement = self.run / 'replacement'
        replacement.write_bytes(SAFE + b'private=SECRET_REPLACEMENT\n')
        real_fdopen = os.fdopen
        swapped = False
        def swap_after_open(fd, mode, *args, **kwargs):
            nonlocal swapped
            if mode == 'rb' and not swapped and os.fstat(fd).st_ino == original_inode:
                swapped = True
                # Retain the old inode with nlink=1: opened-file metadata alone
                # cannot distinguish this from the current directory entry.
                self.properties.rename(self.run / 'old-entry')
                os.replace(replacement, self.properties)
            return real_fdopen(fd, mode, *args, **kwargs)
        with patch.object(self.guard.os, 'fdopen', side_effect=swap_after_open):
            with self.assertRaises(self.guard.ConfigError):
                self.attest()
        self.assertTrue(swapped)
        self.assertEqual(self.properties.read_bytes(), SAFE + b'private=SECRET_REPLACEMENT\n')

    def test_same_bytes_entry_replacement_between_read_and_rename_refuses(self):
        original = b'private=SECRET\nonline-mode=true\n'
        self.properties.write_bytes(original)
        replacement = self.run / 'replacement'
        replacement.write_bytes(original)
        inode = replacement.stat().st_ino
        real_read = self.guard._read
        reads = 0
        def swap_after_read(descriptor, **kwargs):
            nonlocal reads
            data = real_read(descriptor, **kwargs)
            if kwargs.get('name', 'server.properties') == 'server.properties':
                reads += 1
                if reads == 2:
                    os.replace(replacement, self.properties)
            return data
        with patch.object(self.guard, '_read', side_effect=swap_after_read):
            with self.assertRaises(self.guard.ConfigError):
                self.prepare()
        self.assertEqual(reads, 2)
        self.assertEqual(self.properties.stat().st_ino, inode)
        self.assertEqual(self.properties.read_bytes(), original)

    def test_temporary_entry_substitution_refuses_before_replacement(self):
        original = b'online-mode=true\nprivate=SECRET\n'
        self.properties.write_bytes(original)
        real_fsync = os.fsync
        swapped = False
        def swap_on_fsync(fd):
            nonlocal swapped
            real_fsync(fd)
            if not swapped:
                temporary = list(self.run.glob('.guard-*'))
                if temporary:
                    swapped = True
                    temporary[0].unlink()
                    temporary[0].write_bytes(SAFE + b'private=SECRET_SUBSTITUTION\n')
        with patch.object(self.guard.os, 'fsync', side_effect=swap_on_fsync):
            with self.assertRaises(self.guard.ConfigError):
                self.prepare()
        self.assertTrue(swapped)
        self.assertEqual(self.properties.read_bytes(), original)

    def test_entry_substitution_immediately_after_replacement_refuses(self):
        self.properties.write_bytes(b'online-mode=true\n')
        replacement = self.run / 'replacement'
        replacement.write_bytes(SAFE)
        replacement_inode = replacement.stat().st_ino
        real_replace = os.replace
        swapped = False
        def swap_after_replace(src, dst, **kwargs):
            nonlocal swapped
            real_replace(src, dst, **kwargs)
            if dst == 'server.properties':
                swapped = True
                real_replace(replacement, self.properties)
        with patch.object(self.guard.os, 'replace', side_effect=swap_after_replace):
            with self.assertRaises(self.guard.ConfigError):
                self.prepare()
        self.assertTrue(swapped)
        self.assertEqual(self.properties.stat().st_ino, replacement_inode)
        self.assertEqual(self.properties.read_bytes(), SAFE)

    def test_cli_holds_exclusive_lock_while_emitting_attestation(self):
        self.properties.write_bytes(SAFE)
        class LockCheckingOutput(io.StringIO):
            def write(output, text):
                if text:
                    with self.assertRaises(self.guard.ConfigError):
                        self.attest()
                return super().write(text)
        output = LockCheckingOutput()
        with patch.object(self.guard.Path, 'cwd', return_value=self.run), redirect_stdout(output):
            status = self.guard.main(['attest'])
        self.assertEqual(status, 0)
        self.assertEqual(json.loads(output.getvalue())['settings'], EXPECTED)
        self.assertEqual(self.attest()['settings'], EXPECTED)

    def test_temporary_fsync_failure_cleans_up_without_changing_original(self):
        original = b'online-mode=true\nprivate=SECRET\n'
        self.properties.write_bytes(original)
        with patch.object(self.guard.os, 'fsync', side_effect=OSError('SECRET_FSYNC_PATH')):
            with self.assertRaises(self.guard.ConfigError) as caught:
                self.prepare()
        self.assertNotIn('SECRET', str(caught.exception))
        self.assertEqual(self.properties.read_bytes(), original)
        self.assertEqual({p.name for p in self.run.iterdir()}, {'server.properties', 'eula.txt'})


if __name__ == '__main__':
    unittest.main()
