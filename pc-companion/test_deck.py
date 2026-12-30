"""python -m unittest test_deck   (uses a temporary deck; never opens anything on the PC)"""
import http.client
import json
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

import deck


class DeckTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        d = Path(self.tmp.name)
        self.opened = []
        self.icons = []
        patches = [mock.patch.object(deck, "CONFIG", d / "deck.json"), mock.patch.object(deck, "ICONS", d / "icons"),
                   mock.patch.object(deck, "LOCKFILE", d / "deck.lock"), mock.patch.object(deck, "log"),
                   mock.patch.object(deck, "make_icon", self.icons.append),
                   mock.patch.object(deck, "icon_job", self.icons.append),
                   mock.patch.object(deck, "_apps_cache", [("Notes App", r"C:\Windows\notepad.exe")]),
                   mock.patch.object(deck, "_apps_at", 1e12),
                   mock.patch.object(deck, "open_target", lambda k, t: self.opened.append((k, t)))]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)
        self.addCleanup(self.tmp.cleanup)
        deck.save({"token": "t" * 24, "columns": 0, "tiles": [
            {"id": "aaaaaa", "label": "Site", "type": "url", "target": "https://a.com"},
            {"id": "bbbbbb", "label": "Tool", "type": "cmd", "target": "echo secret-path"},
            {"id": "cccccc", "label": "Mute", "type": "key", "target": "volume_mute"}]})

    def labels(self):
        return [t["label"] for t in deck.load()["tiles"]]

    def test_phone_move_rename_remove(self):
        deck.phone_edit({"op": "move", "id": "cccccc", "index": 0})
        self.assertEqual(self.labels(), ["Mute", "Site", "Tool"])
        deck.phone_edit({"op": "rename", "id": "cccccc", "label": " Quiet "})
        deck.phone_edit({"op": "remove", "id": "aaaaaa"})
        self.assertEqual(self.labels(), ["Quiet", "Tool"])
        for bad in ({"op": "remove", "id": "1"}, {"op": "remove", "id": "Tool"}, {"op": "rename", "id": "bbbbbb", "label": " "}):
            with self.assertRaises(ValueError):
                deck.phone_edit(bad)
        self.assertEqual(self.labels(), ["Quiet", "Tool"])

    def test_phone_cannot_supply_commands(self):
        for bad in ({"kind": "cmd", "label": "x", "target": "calc"}, {"kind": "url", "url": "file:///C:/x.exe"},
                    {"kind": "url", "url": "ms-settings:about"}, {"kind": "url", "url": "javascript:alert(1)"},
                    {"kind": "url", "url": "C:\\Windows\\calc.exe"}, {"kind": "url", "url": "calc"},
                    {"kind": "key", "key": "win+r"}, {"kind": "app", "name": "C:\\Windows\\calc.exe"},
                    {"kind": "multi", "label": "x", "phone": ["cmd:calc"]},
                    {"kind": "multi", "label": "x", "steps": ["cmd:calc"]},
                    {"kind": "multi", "label": "x", "tiles": ["nope"]}):
            with self.assertRaises(ValueError, msg=str(bad)):
                deck.phone_edit(dict(bad, op="add"))
        self.assertEqual(len(self.labels()), 3)

    def test_phone_add(self):
        deck.phone_edit({"op": "add", "kind": "url", "url": "www.example.org/a"})
        deck.phone_edit({"op": "add", "kind": "app", "name": "Notes App"})
        deck.phone_edit({"op": "add", "kind": "key", "key": "media_next"})
        self.assertEqual(self.labels()[3:], ["Example", "Notes App", "Next"])
        self.assertEqual(deck.load()["tiles"][3]["target"], "https://www.example.org/a")

    def test_routine_from_phone_runs_in_order(self):
        deck.phone_edit({"op": "add", "kind": "multi", "label": "Study", "tiles": ["cccccc", "aaaaaa"], "phone": ["dnd=on", "timer=25"]})
        t = deck.load()["tiles"][-1]
        ok, msg, phone = deck.launch_tile(t)
        self.assertTrue(ok)
        self.assertEqual(self.opened, [("key", "volume_mute"), ("url", "https://a.com")])
        self.assertEqual(phone, ["dnd=on", "timer=25"])
        deck.phone_edit({"op": "add", "kind": "multi", "label": "Again", "tiles": [t["id"], "cccccc"]})
        self.assertEqual(len(deck.load()["tiles"][-1]["steps"]), 5)  # flattened

    def test_failed_step_does_not_stop_the_rest(self):
        def boom(kind, target):
            if kind == "cmd":
                raise OSError("secret-path missing")
            self.opened.append(target)
        t = deck.add_tile("R", steps=["cmd:echo secret-path", "https://b.com"])
        with mock.patch.object(deck, "open_target", boom):
            ok, msg, _ = deck.launch_tile(t)
        self.assertFalse(ok)
        self.assertEqual(self.opened, ["https://b.com"])
        self.assertNotIn("secret", msg.lower())

    def test_step_validation(self):
        self.assertEqual(deck.parse_step("wait:1.5"), {"type": "wait", "target": "1.5"})
        self.assertEqual(deck.parse_step("ctrl+s")["type"], "key")
        for bad in ("wait:0", "wait:99", "wait:x", "phone:timer=0", "phone:reboot", "", {"type": "multi", "target": "x"}):
            with self.assertRaises(ValueError, msg=str(bad)):
                deck.parse_step(bad)
        with self.assertRaises(ValueError):
            deck.parse_steps(["wait:1"] * 21)

    def test_concurrent_edits_are_not_lost(self):
        ts = [threading.Thread(target=deck.add_tile, args=("T%d" % i, "https://x.com"), kwargs={"fetch_icon": False}) for i in range(12)]
        [t.start() for t in ts]
        [t.join() for t in ts]
        self.assertEqual(len(self.labels()), 15)

    def test_broken_config_is_kept(self):
        deck.CONFIG.write_text("{oops", encoding="utf-8")
        with mock.patch.object(deck, "seed"):
            deck.load()
        self.assertEqual(deck.CONFIG.with_name("deck.broken.json").read_text(encoding="utf-8"), "{oops")

    def test_http(self):
        srv = deck.Server(("127.0.0.1", 0), deck.Handler)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)

        def call(method, path, body=None, token="t" * 24):
            c = http.client.HTTPConnection("127.0.0.1", srv.server_port, timeout=10)
            c.request(method, path, json.dumps(body) if body else None, {"X-Deck-Token": token})
            r = c.getresponse()
            data = r.read()
            c.close()
            return r.status, data.decode()
        for m, p in (("GET", "/api/deck"), ("GET", "/api/apps"), ("POST", "/api/edit"), ("POST", "/api/launch")):
            self.assertEqual(call(m, p, token="wrong")[0], 401, p)
        code, text = call("GET", "/api/deck")
        self.assertEqual(code, 200)
        self.assertNotIn("secret-path", text)
        apps = json.loads(call("GET", "/api/apps")[1])
        self.assertEqual((apps["ready"], apps["apps"]), (True, ["Notes App"]))
        self.assertTrue(json.loads(call("POST", "/api/edit", {"op": "remove", "id": "aaaaaa"})[1])["ok"])
        self.assertFalse(json.loads(call("POST", "/api/edit", {"op": "add", "kind": "cmd"})[1])["ok"])
        self.assertTrue(json.loads(call("POST", "/api/launch", {"id": "cccccc"})[1])["ok"])
        self.assertEqual(self.opened, [("key", "volume_mute")])
        with self.assertRaises(OSError):  # a second copy can't share the port
            deck.Server(("127.0.0.1", srv.server_port), deck.Handler)


if __name__ == "__main__":
    unittest.main()
