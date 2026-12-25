"""Runs the builder on a small made-up system_tw image. python3 -m unittest discover tools/firmware"""
import os, struct, subprocess, sys, tempfile, unittest, zipfile

sys.path.insert(0, os.path.dirname(__file__))
import build_system_tw as b

LABEL = b"u:object_r:system_file:s0\0"


def axml(package, permissions=()):
    """A minimal binary manifest."""
    strings = ["package", "manifest", "uses-permission", "name", package, *permissions]
    data, offs = b"", []
    for s in strings:
        offs.append(len(data))
        data += struct.pack("<H", len(s)) + s.encode("utf-16-le") + b"\0\0"
    data += b"\0" * (-len(data) % 4)
    start = 28 + 4 * len(offs)
    pool = struct.pack("<HHIIIIII", 1, 28, start + len(data), len(offs), 0, 0, start, 0) + struct.pack(f"<{len(offs)}I", *offs) + data

    def tag(name, attr, value):
        body = struct.pack("<IiiiHHHHHH", 1, -1, -1, name, 20, 20, 1, 0, 0, 0) + struct.pack("<iiiHBBi", -1, attr, value, 8, 0, 3, value)
        return struct.pack("<HHI", 0x102, 16, 8 + len(body)) + body
    rest = pool + tag(1, 0, 4) + b"".join(tag(2, 3, 5 + i) for i in range(len(permissions)))
    return struct.pack("<HHI", 3, 8, 8 + len(rest)) + rest


def apk(path, package, permissions=(), files=()):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("AndroidManifest.xml", axml(package, permissions))
        for n, data in files:
            z.writestr(n, data)


class BuildTest(unittest.TestCase):
    def setUp(self):
        self.t = tempfile.TemporaryDirectory()
        self.addCleanup(self.t.cleanup)
        d = self.t.name
        root = f"{d}/root"
        for folder, package in (("TW_a5", "com.tw.service"), ("Rev", "com.tw.reverse"), ("CarMate", "com.dofun.carassistant.car"),
                                ("Radio", "com.tw.radio"), ("Bt", "com.tw.bt"), ("Other", "com.example.unknown")):
            apk(f"{root}/priv-app/{folder}/{folder}.apk", package, files=[("x", os.urandom(9000))])
        os.makedirs(f"{root}/priv-app/CarMate/oat/arm")
        with open(f"{root}/priv-app/CarMate/oat/arm/CarMate.odex", "wb") as f:
            f.write(os.urandom(20000))
        apk(f"{root}/overlay/com.tw.radio.theme_T100.apk", "com.tw.radio.theme")
        os.makedirs(f"{root}/lib")
        with open(f"{root}/lib/libtwutilcan.so", "wb") as f:
            f.write(os.urandom(5000))
        os.makedirs(f"{root}/etc")
        self.stock, self.out, self.mmi = f"{d}/stock.img", f"{d}/new.img", f"{d}/apk/MMI.apk"
        self.image(root, self.stock, "48M")
        apk(self.mmi, "com.openlauncher.app", ["android.permission.WRITE_SECURE_SETTINGS", "com.other.THING"],
            [("lib/armeabi-v7a/libapp.so", os.urandom(300000)), ("lib/x86_64/libapp.so", b"no")])

    def image(self, root, path, size):
        subprocess.run(["mke2fs", "-q", "-t", "ext4", "-d", root, path, size], check=True, stderr=subprocess.DEVNULL)
        with open(f"{self.t.name}/label", "wb") as f:
            f.write(LABEL)
        img = b.Image(path, self.t.name)
        img.run(*(f'ea_set -f {self.t.name}/label "{p}" security.selinux' for p, _, _ in list(img.walk("/")) if "lost+found" not in p), write=True)

    def build(self, stage, **kw):
        remove = set().union(*(p for s, p in b.STAGES.items() if s <= stage))
        with tempfile.TemporaryDirectory() as tmp:
            return b.build(kw.get("stock", self.stock), kw.get("apk", self.mmi), self.out, kw.get("remove", remove), tmp)

    def test_first_stage(self):
        before = b.sha256(self.stock)
        gone, left = self.build(1)
        self.assertEqual(["com.dofun.carassistant.car"], sorted(gone))
        self.assertIn("com.tw.radio", left)
        self.assertEqual(before, b.sha256(self.stock))
        img = b.Image(self.out, self.t.name)
        self.assertNotIn("CarMate", img.ls("/priv-app"))
        with open(self.mmi, "rb") as f:
            self.assertEqual(f.read(), img.read("/priv-app/MMI/MMI.apk"))
        self.assertEqual({"libapp.so"}, set(img.ls("/priv-app/MMI/lib/arm")))
        xml = img.read("/etc/permissions/privapp-permissions-mmi.xml").decode()
        self.assertIn('"android.permission.WRITE_SECURE_SETTINGS"', xml)
        self.assertNotIn("com.other", xml)
        for p in ("/priv-app/MMI", "/priv-app/MMI/lib/arm/libapp.so", "/etc/permissions"):
            self.assertEqual(LABEL, img.label(p))
        self.assertIn("Mode:  0644", img.run('stat "/priv-app/MMI/MMI.apk"'))
        self.assertIn("Mode:  0755", img.run('stat "/priv-app/MMI"'))

    def test_later_stages_take_themes_and_bluetooth(self):
        gone, left = self.build(3)
        self.assertEqual({"com.dofun.carassistant.car", "com.tw.radio", "com.tw.radio.theme", "com.tw.bt"}, set(gone))
        self.assertEqual(["com.example.unknown", "com.tw.reverse", "com.tw.service"], left)

    def refused(self, text, **kw):
        with self.assertRaises(b.Refused) as e:
            self.build(1, **kw)
        self.assertIn(text, str(e.exception))
        self.assertFalse(os.path.exists(self.out))

    def test_never_removes_what_the_car_needs(self):
        for p in b.NEVER:
            self.refused("the car needs these", remove={p})
        self.assertFalse(b.NEVER & set().union(*b.STAGES.values()))

    def test_refuses_the_wrong_files(self):
        apk(f"{self.t.name}/x/x.apk", "com.example.x")
        self.refused("is not MMI", apk=f"{self.t.name}/x/x.apk")
        apk(f"{self.t.name}/r2/priv-app/A/A.apk", "com.a")
        self.image(f"{self.t.name}/r2", f"{self.t.name}/s2.img", "8M")
        self.refused("not this unit", stock=f"{self.t.name}/s2.img")

    def test_refuses_when_it_does_not_fit(self):
        apk(self.mmi, "com.openlauncher.app", files=[("big", os.urandom(45 << 20))])
        self.refused("no room")

    def test_refuses_a_damaged_image(self):
        with open(self.stock, "r+b") as f:
            f.seek(1024 + 12)  # free block count
            f.write(b"\x01\0\0\0")
            f.seek(4096)
            f.write(os.urandom(4096))
        self.refused("")

    def test_refuses_an_image_that_has_mmi(self):
        self.build(1)
        os.rename(self.out, f"{self.t.name}/again.img")
        self.refused("already", stock=f"{self.t.name}/again.img")


if __name__ == "__main__":
    unittest.main()
