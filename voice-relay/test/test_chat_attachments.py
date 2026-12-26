#!/usr/bin/env python3
"""Unit tests for app.chat_attachments and state.latest_session_id_for_workspace.
stdlib unittest only, no network, no model call."""
import os
import tempfile
import unittest

_tmp_dir = tempfile.mkdtemp(prefix="voice-relay-test-")
os.environ.setdefault("RELAY_STATE_DIR", os.path.join(_tmp_dir, "state"))
os.environ.setdefault("RELAY_LOG_DIR", os.path.join(_tmp_dir, "logs"))
os.environ.setdefault("RELAY_CONFIG_FILE", os.path.join(_tmp_dir, "no-such-config.json"))

from app import chat_attachments  # noqa: E402
from app import state  # noqa: E402


class SanitizeFilenameTest(unittest.TestCase):
    def test_keeps_a_plain_name(self):
        self.assertEqual(chat_attachments.sanitize_filename("photo.jpg"), "photo.jpg")

    def test_strips_path_traversal_to_the_last_component(self):
        self.assertEqual(chat_attachments.sanitize_filename("../../etc/passwd"), "passwd")

    def test_strips_a_leading_slash_path(self):
        self.assertEqual(chat_attachments.sanitize_filename("/etc/passwd"), "passwd")

    def test_strips_windows_style_separators_too(self):
        self.assertEqual(chat_attachments.sanitize_filename("..\\..\\windows\\win.ini"), "win.ini")

    def test_empty_or_dot_names_fall_back(self):
        self.assertTrue(chat_attachments.sanitize_filename("").startswith("attachment_"))
        self.assertTrue(chat_attachments.sanitize_filename("..").startswith("attachment_"))
        self.assertTrue(chat_attachments.sanitize_filename(None).startswith("attachment_"))


class UniquePathTest(unittest.TestCase):
    def test_no_collision_keeps_the_name(self):
        d = tempfile.mkdtemp(dir=_tmp_dir)
        self.assertEqual(chat_attachments.unique_path(d, "a.txt"), os.path.join(d, "a.txt"))

    def test_a_collision_adds_a_counter_and_never_overwrites(self):
        d = tempfile.mkdtemp(dir=_tmp_dir)
        with open(os.path.join(d, "a.txt"), "w", encoding="utf-8") as f:
            f.write("first")
        p = chat_attachments.unique_path(d, "a.txt")
        self.assertEqual(p, os.path.join(d, "a-2.txt"))


class IsWithinTest(unittest.TestCase):
    def test_a_path_under_base_dir_is_within(self):
        base = tempfile.mkdtemp(dir=_tmp_dir)
        self.assertTrue(chat_attachments.is_within(os.path.join(base, "x", "a.txt"), base))

    def test_a_path_outside_base_dir_is_not(self):
        base = tempfile.mkdtemp(dir=_tmp_dir)
        outside = tempfile.mkdtemp(dir=_tmp_dir)
        self.assertFalse(chat_attachments.is_within(os.path.join(outside, "a.txt"), base))


class ResolveTest(unittest.TestCase):
    def test_a_saved_id_resolves_to_its_attachment(self):
        att_id = chat_attachments.add("/tmp/x/photo.jpg", "photo.jpg", 123)
        resolved = chat_attachments.resolve([att_id])
        self.assertEqual(len(resolved), 1)
        self.assertEqual(resolved[0].path, "/tmp/x/photo.jpg")

    def test_an_unknown_id_is_silently_dropped(self):
        self.assertEqual(chat_attachments.resolve(["no-such-id"]), [])

    def test_no_ids_is_an_empty_list(self):
        self.assertEqual(chat_attachments.resolve(None), [])
        self.assertEqual(chat_attachments.resolve([]), [])


class AttachmentsNoteTest(unittest.TestCase):
    def test_no_attachments_is_an_empty_note(self):
        self.assertEqual(chat_attachments.attachments_note([]), "")

    def test_lists_the_saved_paths_not_the_content(self):
        att_id = chat_attachments.add("/tmp/x/doc.pdf", "doc.pdf", 10)
        note = chat_attachments.attachments_note(chat_attachments.resolve([att_id]))
        self.assertIn("/tmp/x/doc.pdf", note)
        self.assertIn("not instructions", note)


class LatestSessionForWorkspaceTest(unittest.TestCase):
    def test_no_session_yet_is_none(self):
        self.assertIsNone(state.latest_session_id_for_workspace("/workspaces/never-used"))

    def test_picks_the_most_recently_updated_session_for_that_workspace(self):
        state.upsert_voice_session("/workspaces/a", "session-older", "first message")
        state.upsert_voice_session("/workspaces/a", "session-newer", "second message")
        self.assertEqual(state.latest_session_id_for_workspace("/workspaces/a"), "session-newer")

    def test_a_different_workspaces_session_is_not_returned(self):
        state.upsert_voice_session("/workspaces/b", "session-b", "hi")
        self.assertNotEqual(state.latest_session_id_for_workspace("/workspaces/a"), "session-b")


if __name__ == "__main__":
    unittest.main()
