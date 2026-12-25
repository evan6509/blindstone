"""Source contracts only: no compilation, Mixin application, or network proof."""
import json
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
CONFIG = 'blindstone-gametest.mixins.json'
PACKAGE = 'com.evanchubbuck.blindstone.gametest.mixin'
MIXIN = 'OfflineServicesDiscoveryMixin'
SOURCE = ROOT / 'src/gametest/java' / Path(*PACKAGE.split('.')) / (MIXIN + '.java')
OWNER = 'com/mojang/authlib/services/MinecraftServicesDiscoveryService'
DESCRIPTOR = '(Ljava/net/Proxy;)L' + OWNER + ';'


def without_comments(source):
    return re.sub(r'"(?:\\.|[^"\\])*"|//[^\n]*|/\*.*?\*/',
                  lambda match: match[0] if match[0].startswith('"') else ' ',
                  source, flags=re.DOTALL)


def annotation_arguments(source, name):
    """Read one balanced annotation, allowing whitespace and nested annotations."""
    match = re.search(r'@' + re.escape(name) + r'\s*\(', source)
    if match is None:
        raise AssertionError(f'Missing @{name} annotation')
    start, depth = match.end(), 1
    for token in re.finditer(r'"(?:\\.|[^"\\])*"|[()]', source[start:]):
        if token[0] == '(':
            depth += 1
        elif token[0] == ')':
            depth -= 1
            if depth == 0:
                return source[start:start + token.start()]
    raise AssertionError(f'Unclosed @{name} annotation')


def string_argument(arguments, name):
    match = re.search(r'\b' + re.escape(name) + r'\s*=\s*("(?:\\.|[^"\\])*")', arguments)
    if match is None:
        raise AssertionError(f'Missing string argument {name}')
    return json.loads(match[1])


def json_strings(value):
    if isinstance(value, str):
        yield value
    elif isinstance(value, list):
        for child in value:
            yield from json_strings(child)
    elif isinstance(value, dict):
        for child in value.values():
            yield from json_strings(child)


class GameTestOfflineDiscoveryContract(unittest.TestCase):
    def source(self):
        self.assertTrue(SOURCE.is_file(), 'Missing GameTest-only offline discovery Mixin')
        return without_comments(SOURCE.read_text())

    def test_gametest_metadata_registers_required_mixin(self):
        resources = ROOT / 'src/gametest/resources'
        metadata = json.loads((resources / 'fabric.mod.json').read_text())
        configs = [entry if isinstance(entry, str) else entry['config']
                   for entry in metadata.get('mixins', [])]
        self.assertIn(CONFIG, configs, 'GameTest mod must register the offline discovery Mixin config')
        config = json.loads((resources / CONFIG).read_text())
        self.assertIs(config.get('required'), True)
        self.assertEqual(config.get('package'), PACKAGE)
        self.assertIn(MIXIN, config.get('mixins', []))
        self.assertEqual(config.get('compatibilityLevel'), 'JAVA_25')
        self.assertEqual(config.get('injectors', {}).get('defaultRequire'), 1)
        source = self.source()
        self.assertRegex(source, r'\bpackage\s+' + re.escape(PACKAGE) + r'\s*;')
        self.assertRegex(source, r'\bclass\s+' + MIXIN + r'\b')

    def test_redirect_pins_exact_main_invocation_and_requires_exactly_one_match(self):
        source = self.source()
        self.assertRegex(source, r'import\s+net\.minecraft\.server\.Main\s*;')
        self.assertRegex(annotation_arguments(source, 'Mixin'), r'\bMain\s*\.\s*class\b')
        redirect = annotation_arguments(source, 'Redirect')
        self.assertEqual(string_argument(redirect, 'method'), 'main([Ljava/lang/String;)V')
        self.assertRegex(redirect, r'\brequire\s*=\s*1\b', 'Redirect must declare a lower bound of one invocation')
        self.assertRegex(redirect, r'\ballow\s*=\s*1\b', 'Redirect must declare an upper bound of one invocation')
        at = annotation_arguments(redirect, 'At')
        self.assertEqual(string_argument(at, 'value'), 'INVOKE')
        self.assertEqual(string_argument(at, 'target'), 'L' + OWNER + ';create' + DESCRIPTOR)
        self.assertRegex(at, r'\bremap\s*=\s*false\b', 'Authlib target must retain its exact descriptor')
        self.assertNotRegex(at, r'\bordinal\s*=', 'Do not hide additional factory matches behind an ordinal')

    def test_static_handler_returns_exact_offline_factory_with_same_proxy(self):
        source = self.source()
        self.assertRegex(source, r'import\s+com\.mojang\.authlib\.services\.MinecraftServicesDiscoveryService\s*;')
        self.assertRegex(source, r'import\s+java\.net\.Proxy\s*;')
        redirect = re.search(r'@Redirect\s*\(', source)
        self.assertIsNotNone(redirect)
        self.assertEqual(source.count('@Redirect'), 1)
        end = redirect.end() + len(annotation_arguments(source, 'Redirect')) + 1
        handler = re.match(
            r'\s*private\s+static\s+MinecraftServicesDiscoveryService\s+'
            r'blindstone\$offlineDiscovery\s*\(\s*Proxy\s+(\w+)\s*\)\s*\{([^{}]*)\}', source[end:])
        self.assertIsNotNone(handler, 'Redirect must annotate the static (Proxy) discovery-service handler')
        self.assertRegex(handler[2], r'^\s*return\s+MinecraftServicesDiscoveryService\s*\.\s*'
                         r'createOffline\s*\(\s*' + re.escape(handler[1]) + r'\s*\)\s*;\s*$')

    def test_production_metadata_does_not_register_test_hook(self):
        resources = ROOT / 'src/main/resources'
        self.assertTrue((resources / 'fabric.mod.json').is_file())
        for path in resources.rglob('*.json'):
            with self.subTest(path=path.relative_to(ROOT)):
                for value in json_strings(json.loads(path.read_text())):
                    self.assertNotIn(CONFIG, value)
                    self.assertNotIn(MIXIN, value)
                    self.assertNotIn(PACKAGE, value)
        self.assertFalse((resources / CONFIG).exists())
        self.assertEqual(list((ROOT / 'src/main/java').rglob(MIXIN + '.java')), [])


if __name__ == '__main__':
    unittest.main()
