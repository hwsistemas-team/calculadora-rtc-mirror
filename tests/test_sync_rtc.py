import json
import sqlite3
import sys
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))

import sync_rtc


class DatabasePublicationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def make_database(self, filename, rates, install_time):
        path = self.root / filename
        with closing(sqlite3.connect(path)) as conn, conn:
            conn.executescript(
                "CREATE TABLE VERSAO_BASE_DADO (VRBD_ID, VRBD_VERSAO_BASE_DADO, VRBD_DATA);"
                "CREATE TABLE tax_rates (name TEXT, value INTEGER);"
                "CREATE TABLE flyway_schema_history (installed_on TEXT);"
            )
            conn.executemany("INSERT INTO tax_rates VALUES (?, ?)", rates)
            conn.execute("INSERT INTO flyway_schema_history VALUES (?)", (install_time,))
            conn.execute("INSERT INTO VERSAO_BASE_DADO VALUES (74, 'V0074', ?)", (install_time,))
        return path

    def test_same_rates_and_schema_skip_binary_changes(self):
        rates = [("CBS", 1), ("IBS", 2)]
        old = self.make_database("old.db", rates, "2026")
        rebuilt = self.make_database("rebuilt.db", reversed(rates), "2027")

        self.assertNotEqual(old.read_bytes(), rebuilt.read_bytes())
        self.assertEqual(sync_rtc.database_info(old), sync_rtc.database_info(rebuilt))

    def test_only_data_changes_without_bumping_internal_version(self):
        old = self.make_database("old.db", [("CBS", 1)], "2026")
        updated = self.make_database("updated.db", [("CBS", 2)], "2027")

        self.assertEqual(sync_rtc.database_info(updated)[0], "v0074")
        self.assertNotEqual(sync_rtc.database_info(old)[1], sync_rtc.database_info(updated)[1])
        with patch.object(sync_rtc, "tag_commit", side_effect=["old-mirror-commit", None]):
            self.assertEqual(
                sync_rtc.database_release_name("v0074", "new-mirror-commit", "2026-12-31T16:53:35Z"),
                "v0074-2026-12-31T16-53-35",
            )

    def test_retry_after_publish_recognizes_existing_database(self):
        path = self.make_database("published.db", [("IBS", 2)], "2026")
        version, fingerprint = sync_rtc.database_info(path)

        with (
            patch.object(sync_rtc, "tag_commit", return_value="same-commit"),
            patch.object(sync_rtc, "mirror_releases", return_value={version: {"draft": False}}),
            patch.object(sync_rtc, "download_database", return_value=path),
            patch.object(sync_rtc, "run") as run,
        ):
            self.assertEqual(
                sync_rtc.publish_database(
                    "mirror", version, path, fingerprint, "same-commit",
                    {"published_at": "2026-12-31T16:53:35Z"}, self.root,
                ),
                version,
            )
            run.assert_not_called()

    def test_first_sync_keeps_legacy_database_and_publishes_180(self):
        state = self.root / "state" / "database.json"
        metadata = {
            "tag": "1.8.0",
            "sha": "upstream-180",
            "published_at": "2026-12-31T16:53:35Z",
        }
        with (
            patch.object(sync_rtc, "DATABASE_STATE", state),
            patch.object(sync_rtc, "git", side_effect=[
                "v0074\n1.7.3\n1.8.0", "", json.dumps(metadata), "mirror-180", "",
            ]),
            patch.object(sync_rtc, "database_inputs", return_value="same-input"),
            patch.object(sync_rtc, "download_database"),
            patch.object(sync_rtc, "export_source"),
            patch.object(sync_rtc, "build_database"),
            patch.object(sync_rtc, "database_info", side_effect=[
                ("v0074", "legacy"), ("v0074", "official-173"), ("v0078", "official-180"),
            ]),
            patch.object(sync_rtc, "write_commit"),
            patch.object(sync_rtc, "publish_database", return_value="v0078") as publish,
        ):
            sync_rtc.sync_database("mirror")

        publish.assert_called_once()
        self.assertEqual(publish.call_args.args[1], "v0078")
        self.assertEqual(json.loads(state.read_text())["database_tag"], "v0078")


if __name__ == "__main__":
    unittest.main()
