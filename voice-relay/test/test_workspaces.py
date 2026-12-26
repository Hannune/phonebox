#!/usr/bin/env python3
"""Unit tests for app.workspaces. stdlib unittest only."""
import json
import os
import tempfile
import unittest

_tmp_dir = tempfile.mkdtemp(prefix="voice-relay-test-")
_root = os.path.join(_tmp_dir, "my-app")
os.makedirs(os.path.join(_root, "src"))
os.makedirs(os.path.join(_root, ".git"))
os.makedirs(os.path.join(_root, "node_modules"))
os.makedirs(os.path.join(_root, "secrets"))
with open(os.path.join(_root, "README.md"), "w", encoding="utf-8") as f:
    f.write("hi")

os.environ.setdefault("RELAY_STATE_DIR", os.path.join(_tmp_dir, "state"))
_config_path = os.path.join(_tmp_dir, "config.json")
with open(_config_path, "w", encoding="utf-8") as f:
    json.dump({"workspaces": [{"path": _root, "label": "my app"}]}, f)
os.environ.setdefault("RELAY_CONFIG_FILE", _config_path)

from app import workspaces  # noqa: E402


class ListRootsTest(unittest.TestCase):
    def test_returns_the_configured_roots(self):
        self.assertEqual(workspaces.list_roots(), [{"path": _root, "name": "my app"}])


class AllowedRootForTest(unittest.TestCase):
    def test_the_root_itself_is_allowed(self):
        self.assertEqual(workspaces.allowed_root_for(_root), _root)

    def test_a_descendant_is_allowed(self):
        self.assertEqual(workspaces.allowed_root_for(os.path.join(_root, "src")), _root)

    def test_outside_every_root_is_not_allowed(self):
        self.assertIsNone(workspaces.allowed_root_for(os.path.join(_tmp_dir, "other")))

    def test_a_sibling_with_the_root_as_a_prefix_of_its_name_is_not_allowed(self):
        # e.g. root "/x/my-app" must not also allow "/x/my-app-2".
        self.assertIsNone(workspaces.allowed_root_for(_root + "-2"))


class SymlinkEscapeTest(unittest.TestCase):
    """A symlink inside an allowed root pointing outside it must not let path/listdir
    reach outside, even though its own lexical (normpath) form still starts with the
    allowed root's own prefix string."""

    @classmethod
    def setUpClass(cls):
        cls.outside = os.path.join(_tmp_dir, "outside-secret")
        os.makedirs(cls.outside, exist_ok=True)
        with open(os.path.join(cls.outside, "flag.txt"), "w", encoding="utf-8") as f:
            f.write("should never be reachable")
        cls.link = os.path.join(_root, "escape-link")
        if not os.path.islink(cls.link):
            os.symlink(cls.outside, cls.link)

    def test_a_symlink_to_outside_the_root_is_not_allowed(self):
        self.assertIsNone(workspaces.allowed_root_for(self.link))

    def test_listing_through_the_symlink_is_none_not_the_outside_folder(self):
        self.assertIsNone(workspaces.list_subfolders(self.link))

    def test_dotdot_out_of_the_root_is_not_allowed(self):
        self.assertIsNone(workspaces.allowed_root_for(os.path.join(_root, "..")))


class DeniedPathItselfTest(unittest.TestCase):
    """Asking directly for a denied folder (not just seeing it in a listing) is refused
    the same way, whether named .git or secrets."""

    def test_secrets_itself_is_not_allowed(self):
        self.assertIsNone(workspaces.allowed_root_for(os.path.join(_root, "secrets")))

    def test_a_dotfolder_itself_is_not_allowed(self):
        os.makedirs(os.path.join(_root, ".hidden2"), exist_ok=True)
        self.assertIsNone(workspaces.allowed_root_for(os.path.join(_root, ".hidden2")))

    def test_a_nested_secrets_is_not_allowed(self):
        os.makedirs(os.path.join(_root, "src", "secrets"), exist_ok=True)
        self.assertIsNone(workspaces.allowed_root_for(os.path.join(_root, "src", "secrets")))


class RootSlashTest(unittest.TestCase):
    """A configured root of "/" (allow everything) must still work, not break on the
    empty string rstrip("/") leaves it as."""

    def setUp(self):
        self._orig = workspaces._roots
        workspaces._roots = lambda: [{"path": "/", "label": "everything"}]

    def tearDown(self):
        workspaces._roots = self._orig

    def test_root_slash_allows_an_arbitrary_path(self):
        self.assertEqual(workspaces.allowed_root_for(_root), "/")

    def test_root_slash_still_denies_secrets(self):
        self.assertIsNone(workspaces.allowed_root_for(os.path.join(_root, "secrets")))


class ListSubfoldersTest(unittest.TestCase):
    def test_lists_subfolders_only_not_files(self):
        items = workspaces.list_subfolders(_root)
        names = {i["name"] for i in items}
        self.assertIn("src", names)
        self.assertNotIn("README.md", names)

    def test_hides_git_node_modules_and_secrets(self):
        items = workspaces.list_subfolders(_root)
        names = {i["name"] for i in items}
        self.assertNotIn(".git", names)
        self.assertNotIn("node_modules", names)
        self.assertNotIn("secrets", names)

    def test_hides_any_dotfolder(self):
        os.makedirs(os.path.join(_root, ".hidden"), exist_ok=True)
        items = workspaces.list_subfolders(_root)
        names = {i["name"] for i in items}
        self.assertNotIn(".hidden", names)

    def test_outside_every_root_returns_none(self):
        self.assertIsNone(workspaces.list_subfolders(os.path.join(_tmp_dir, "other")))

    def test_a_missing_folder_inside_an_allowed_root_is_an_empty_list_not_none(self):
        self.assertEqual(workspaces.list_subfolders(os.path.join(_root, "does-not-exist")), [])


if __name__ == "__main__":
    unittest.main()
