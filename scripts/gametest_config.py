"""Narrow disposable GameTest configuration writer/attestor; never launches Java.

No repository/path override exists in the CLI. Calling this from an early Gradle
action does NOT attest a later launch. The guarded Java launcher repeats attestation in the child cwd.
"""
from contextlib import contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import stat
import sys

SETTINGS = {
    'online-mode': 'false',
    'server-ip': '127.0.0.1',
    'server-port': '25467',
    'use-native-transport': 'false',
    'enable-query': 'false',
    'enable-rcon': 'false',
}
MAX_BYTES = 1024 * 1024
WHITESPACE = ' \t\f'
REFUSAL = 'GameTest configuration refused; paths and unknown values redacted'
STABLE = ('st_dev', 'st_ino', 'st_uid', 'st_gid', 'st_mode', 'st_nlink',
          'st_size', 'st_mtime_ns', 'st_ctime_ns')


class ConfigError(Exception):
    """Messages must contain no untrusted paths, keys, values or OS errors."""


def _unescape(text):
    result = []
    index = 0
    while index < len(text):
        char = text[index]
        index += 1
        if char == '\\':
            if index == len(text):
                raise ConfigError('Malformed properties refused')
            char = text[index]
            index += 1
            if char == 'u':
                digits = text[index:index + 4]
                if len(digits) != 4 or any(c not in '0123456789abcdefABCDEF' for c in digits):
                    raise ConfigError('Malformed properties refused')
                char = chr(int(digits, 16))
                index += 4
            else:
                char = {'t': '\t', 'r': '\r', 'n': '\n', 'f': '\f'}.get(char, char)
        result.append(char)
    return ''.join(result)


def _records(data):
    """Java Properties grammar, retaining each original physical byte span.

    Latin-1 is lossless here: protected keys/values are ASCII, unknown records
    are never re-encoded. Only CR/LF terminate natural lines (not form feed).
    Unterminated continuations and NULs refuse instead of guessing.
    """
    if b'\x00' in data:
        raise ConfigError('Malformed properties refused')
    # Preserve original endings/bytes; only CR and LF are line terminators.
    lines = re.findall(rb'[^\r\n]*(?:\r\n|\r|\n|$)', data)
    if lines and not lines[-1]:
        lines.pop()
    records = []
    raw = b''
    logical = ''
    continued = False
    for line in lines:
        raw += line
        text = line.rstrip(b'\r\n').decode('latin-1')
        text = text.lstrip(WHITESPACE)
        # JDK LineReader recognizes comments whenever its logical buffer is
        # empty, including after a physical line containing only a backslash.
        if not logical and (not text or text[0] in '#!'):
            records.append((raw, None, None))
            raw = b''
            continued = False
            continue
        slashes = len(text) - len(text.rstrip('\\'))
        continued = bool(slashes % 2)
        logical += text[:-1] if continued else text
        if continued:
            continue
        end = 0
        while end < len(logical):
            if logical[end] == '\\':
                end += 2
            elif logical[end] in WHITESPACE + '=:':
                break
            else:
                end += 1
        start = end
        while start < len(logical) and logical[start] in WHITESPACE:
            start += 1
        if start < len(logical) and logical[start] in '=:':
            start += 1
        while start < len(logical) and logical[start] in WHITESPACE:
            start += 1
        records.append((raw, _unescape(logical[:end]), _unescape(logical[start:])))
        raw, logical = b'', ''
    if continued:
        raise ConfigError('Unterminated property continuation refused')
    return records


def _verify(data):
    found = {}
    for _, key, value in _records(data):
        if key in SETTINGS:
            if key in found or value != SETTINGS[key]:
                raise ConfigError('Required GameTest configuration mismatch')
            found[key] = value
    if found != SETTINGS:
        raise ConfigError('Required GameTest configuration missing')


def _repository():
    # Never resolve symlinks or derive authority from cwd, CLI or environment.
    source = os.fspath(__file__)
    if (not source.startswith('/') or
            any(part in ('', '.', '..') for part in source.split('/')[1:])):
        raise ConfigError('Repository identity refused')
    helper = Path(source)
    if (helper.name != 'gametest_config.py' or helper.parent.name != 'scripts' or
            helper.parent.parent == Path('/')):
        raise ConfigError('Repository identity refused')
    return helper.parent.parent


def _paths(run_directory, properties_path):
    directory = _repository() / 'build/gametest'
    properties = directory / 'server.properties'
    # Compare strings before Path can normalize dot components or separators.
    if os.fspath(run_directory) != str(directory) or os.fspath(properties_path) != str(properties):
        raise ConfigError('Only canonical disposable GameTest paths are allowed')
    return directory, properties


def _private(metadata, *, directory=False):
    kind = stat.S_ISDIR if directory else stat.S_ISREG
    if (not kind(metadata.st_mode) or metadata.st_uid != os.geteuid() or
            metadata.st_gid != os.getegid() or metadata.st_mode & 0o022 or
            (not directory and metadata.st_nlink != 1)):
        raise ConfigError('Unsafe GameTest ownership or permissions refused')


def _ancestor(metadata, anchor):
    if metadata.st_uid == os.geteuid():
        _private(metadata, directory=True)
    elif (not stat.S_ISDIR(metadata.st_mode) or metadata.st_mode & 0o022 or
          (metadata.st_uid, metadata.st_gid) not in ((0, 0), anchor)):
        raise ConfigError('Untrusted GameTest ancestor refused')


def _signature(metadata):
    return tuple(getattr(metadata, field) for field in STABLE)


def _entry(descriptor, name):
    try:
        return os.stat(name, dir_fd=descriptor, follow_symlinks=False)
    except FileNotFoundError:
        return None


def _require_entry(descriptor, name, expected):
    actual = _entry(descriptor, name)
    if ((actual is None) != (expected is None) or
            (actual is not None and _signature(actual) != _signature(expected))):
        raise ConfigError('GameTest file entry changed during verification')


def _check_directory(links, anchor):
    for parent, name, descriptor, private in links:
        actual = os.stat(name, dir_fd=parent, follow_symlinks=False)
        opened = os.fstat(descriptor)
        if (not stat.S_ISDIR(actual.st_mode) or
                (actual.st_dev, actual.st_ino) != (opened.st_dev, opened.st_ino)):
            raise ConfigError('GameTest directory changed during verification')
        if private:
            _private(opened, directory=True)
        else:
            _ancestor(opened, anchor)


@contextmanager
def _directory(run_directory, properties_path):
    """Verified target/ancestor permissions and a cooperating-writer lock.

    flock is advisory and only serializes cooperating writers. Malicious
    same-UID writers and privileged/mount mutations are outside scope.
    Entry checks detect observed changes,
    not every possible check-to-rename race. No pathname resolve/stat authority.
    """
    descriptors = []
    links = []
    try:
        directory, properties = _paths(run_directory, properties_path)
        flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC
        descriptor = os.open('/', flags)
        descriptors.append(descriptor)
        root_metadata = os.fstat(descriptor)
        # The filesystem root's owner/group are the deployment trust anchor
        # (possibly mapped IDs in a container). It must not be group/world writable.
        anchor = (root_metadata.st_uid, root_metadata.st_gid)
        _ancestor(root_metadata, anchor)

        def descend(parent, component, private):
            child = os.open(component, flags, dir_fd=parent)
            descriptors.append(child)
            links.append((parent, component, child, private))
            if private:
                _private(os.fstat(child), directory=True)
            else:
                _ancestor(os.fstat(child), anchor)
            return child

        root = directory.parent.parent
        for index, component in enumerate(root.parts[1:], 1):
            descriptor = descend(descriptor, component, index == len(root.parts) - 1)
        repository = descriptor
        for component in ('build', 'gametest'):
            descriptor = descend(descriptor, component, True)
        # Lock the directory inode itself: no removable lock-file namespace.
        fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
        _check_directory(links, anchor)

        # Verify Blindstone project identity and the disposable build ignore rule.
        # No Git command, Git metadata access, or root override is needed.
        if re.findall(rb"(?m)^\s*rootProject\.name\s*=\s*['\"]([^'\"]+)['\"]\s*$",
                      _read(repository, name='settings.gradle')) != [b'blindstone']:
            raise ConfigError('Repository identity refused')
        if _read(repository, name='.gitignore') != (
                b'.gradle/\nbuild/\nrun/\n.idea/\n*.iml\n.DS_Store\n__pycache__/\n'):
            raise ConfigError('Disposable build ignore rule refused')
        resources = repository
        for component in ('src', 'main', 'resources'):
            resources = descend(resources, component, True)
        manifest = json.loads(_read(resources, name='fabric.mod.json'))
        if (not isinstance(manifest, dict) or manifest.get('id') != 'blindstone' or
                manifest.get('entrypoints') != {'main': ['com.evanchubbuck.blindstone.BlindstoneMod']}):
            raise ConfigError('Repository identity refused')
        scripts = descend(repository, 'scripts', True)
        _read(scripts, name='gametest_config.py')
        _check_directory(links, anchor)
        yield descriptor, directory, properties, lambda: _check_directory(links, anchor)
        _check_directory(links, anchor)
    except (OSError, ValueError, RuntimeError):
        raise ConfigError('GameTest configuration I/O refused') from None
    finally:
        for descriptor in reversed(descriptors):
            os.close(descriptor)


def _read(descriptor, *, missing=False, name='server.properties'):
    try:
        fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC,
                     dir_fd=descriptor)
    except FileNotFoundError:
        if missing:
            return None
        raise ConfigError('Required GameTest configuration missing') from None
    with os.fdopen(fd, 'rb') as source:
        before = os.fstat(source.fileno())
        _private(before)
        _require_entry(descriptor, name, before)
        if before.st_size > MAX_BYTES:
            raise ConfigError('Unsafe GameTest configuration file refused')
        data = source.read(MAX_BYTES + 1)
        after = os.fstat(source.fileno())
        if _signature(before) != _signature(after) or len(data) > MAX_BYTES:
            raise ConfigError('GameTest configuration changed during verification')
        _require_entry(descriptor, name, after)
    return data


def _attestation(directory, properties, data):
    _verify(data)
    return {'run_directory': str(directory), 'properties_path': str(properties),
            'sha256': hashlib.sha256(data).hexdigest(), 'settings': dict(SETTINGS)}


@contextmanager
def _attested(run_directory, properties_path):
    with _directory(run_directory, properties_path) as (descriptor, directory, properties, check):
        result = _attestation(directory, properties, _read(descriptor))
        check()
        yield result


def attest(run_directory, properties_path):
    """Return a snapshot; only the context API keeps the lock for a handoff."""
    with _attested(run_directory, properties_path) as result:
        return result


@contextmanager
def _prepared(run_directory, properties_path):
    """Atomically replace only protected records; never reads/writes an EULA.

    Intended for a future explicitly authorized prelaunch boundary. No caller
    in the current Gradle build invokes this writer.
    """
    with _directory(run_directory, properties_path) as (descriptor, directory, properties, check):
        original_entry = _entry(descriptor, 'server.properties')
        original = _read(descriptor, missing=True)
        _require_entry(descriptor, 'server.properties', original_entry)
        retained = b''.join(raw for raw, key, _ in _records(original or b'') if key not in SETTINGS)
        if retained and not retained.endswith((b'\r', b'\n')):
            retained += b'\n'
        data = retained + ''.join(f'{key}={value}\n' for key, value in SETTINGS.items()).encode('ascii')
        if len(data) > MAX_BYTES:
            raise ConfigError('Prepared GameTest configuration exceeds size limit')
        _verify(data)
        if data != original:
            name = '.guard-' + secrets.token_hex(16)
            temporary = None
            try:
                fd = os.open(name, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_CLOEXEC,
                             0o600, dir_fd=descriptor)
                with os.fdopen(fd, 'wb') as destination:
                    temporary = os.fstat(destination.fileno())
                    _private(temporary)
                    destination.write(data)
                    destination.flush()
                    os.fsync(destination.fileno())
                    temporary = os.fstat(destination.fileno())
                    check()
                    if _read(descriptor, missing=True) != original:
                        raise ConfigError('GameTest configuration changed during preparation')
                    _require_entry(descriptor, 'server.properties', original_entry)
                    _require_entry(descriptor, name, temporary)
                    # Both entries checked under the exclusive cooperative lock.
                    # This is not atomic CAS against malicious same-UID writers.
                    os.replace(name, 'server.properties', src_dir_fd=descriptor, dst_dir_fd=descriptor)
                    _require_entry(descriptor, 'server.properties', os.fstat(destination.fileno()))
                    os.fsync(descriptor)
            finally:
                try:
                    actual = _entry(descriptor, name)
                    if (temporary is not None and actual is not None and
                            (actual.st_dev, actual.st_ino) == (temporary.st_dev, temporary.st_ino)):
                        os.unlink(name, dir_fd=descriptor)
                except FileNotFoundError:
                    pass
        result = _attestation(directory, properties, _read(descriptor))
        check()
        yield result


def prepare(run_directory, properties_path):
    """Prepare the disposable configuration and release the writer lock."""
    with _prepared(run_directory, properties_path) as result:
        return result


@contextmanager
def locked_attestation_current_directory():
    """Hold the exclusive lock through the guarded launch and audit."""
    directory = Path.cwd()
    with _attested(directory, directory / 'server.properties') as result:
        yield result


def attest_current_directory():
    """Use this process's cwd now, never a cached Gradle configuration value."""
    with locked_attestation_current_directory() as result:
        return result


def refuse():
    print(REFUSAL, file=sys.stderr, flush=True)
    return 125


def main(argv=None):
    args = sys.argv[1:] if argv is None else argv
    try:
        if args == ['attest']:
            context = locked_attestation_current_directory()
        elif args == ['prepare']:
            directory = Path.cwd()
            context = _prepared(directory, directory / 'server.properties')
        else:
            raise ConfigError('Expected exactly one operation: attest or prepare')
        with context as result:
            print(json.dumps(result, sort_keys=True), flush=True)
        return 0
    except (ConfigError, OSError, ValueError, RuntimeError):
        return refuse()


if __name__ == '__main__':
    sys.exit(main())
