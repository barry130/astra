from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parent.parent


class SqlFixtureSafetyTest(unittest.TestCase):
    def test_schema_ddl_validates_dynamic_identifiers_at_execution(self):
        statements = re.compile(
            r'\.execute\(\s*(?:String\.format\(\s*)?"(?:CREATE|DROP)\s+SCHEMA\b[^;]*;',
            re.MULTILINE,
        )
        checked = 0
        for source in ROOT.glob('astral-*/src/test/**/*.java'):
            for statement in statements.finditer(source.read_text(encoding='utf-8')):
                if re.fullmatch(r'\.execute\("[^"]*"\);', statement.group()):
                    continue
                checked += 1
                with self.subTest(source=str(source.relative_to(ROOT)), statement=statement.group()):
                    self.assertIn('SqlIdentifiers.requireSafe(', statement.group())
        self.assertGreater(checked, 0)

    def test_fixture_table_queries_do_not_concatenate_unvalidated_table_names(self):
        unguarded = re.compile(
            r'\.(?:execute|queryForObject)\(\s*"(?:CREATE TABLE |SELECT COUNT\(\*\) FROM )"\s*\+\s*table\b'
        )
        for source in ROOT.glob('astral-*/src/test/**/*.java'):
            with self.subTest(source=str(source.relative_to(ROOT))):
                self.assertIsNone(unguarded.search(source.read_text(encoding='utf-8')))


if __name__ == '__main__':
    unittest.main()
