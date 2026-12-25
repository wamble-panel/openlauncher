#!/usr/bin/env python3
"""Builds MMI's version of the unit's `system_tw` partition from the unit's own copy.

    build_system_tw.py list  system_tw.img
    build_system_tw.py build system_tw.img MMI.apk out.img --stage 1

`system_tw` is a plain ext4 partition that holds nearly every vendor app; Android itself,
the kernel and the boot loader are elsewhere and are not touched. The unit's Android scans
/system_tw/priv-app as privileged apps and reads /system_tw/etc/permissions, so MMI put
there gets system rights without a vendor signature.

Works on image files only, never on a device. The input is only read; the output is a new
file of exactly the same size. Needs debugfs and e2fsck (package e2fsprogs).
"""
import argparse, hashlib, os, re, shutil, struct, subprocess, sys, tempfile, zipfile

# Nothing works without these: no car, no reverse picture, no CarPlay, no way to update.
NEVER = {
    "com.tw.service", "com.tw.service.xt", "com.tw.reverse", "com.tw.car", "com.tw.carchoose",
    "com.tw.ac", "com.tw.carinfoservice", "com.dofun.carsetting", "com.zjinnova.zlink",
    "com.android.bluetooth", "com.tw.keypad",
}
STAGES = {
    # Nothing in the car uses them. CarMate and core can report the car's position and take
    # orders from their servers; the update apps can install software without asking.
    1: {
        "com.dofun.carassistant.car", "com.abupdate.fota_demo_iot", "com.ab2update.fota_demo_iot",
        "com.dofun.market", "com.dofun.dofunweather.main", "com.tw.bug.report", "com.ms.ms2160",
        "cn.cardoor.zt360", "com.tw.net", "com.tw.coreservice", "com.tw.core",
    },
    # MMI does their work: only after radio, USB music, video, sound and AUX were tried in the car.
    2: {
        "com.dofun.variety", "com.tw.radio", "com.tw.radio.theme", "com.tw.music", "com.tw.music.theme",
        "com.tw.video", "com.tw.video.theme", "com.tw.eq", "com.tw.auxin", "com.tw.bootanimation",
        # Only for Huawei phones (HiCar).
        "com.huawei.hisight", "com.huawei.dmsdpdevice", "com.huawei.nearby",
    },
    # Only after MMI's Bluetooth test passed and calls were made with it.
    3: {"com.tw.bt", "com.tw.bt.theme"},
}
ABI = {"armeabi-v7a": "arm", "arm64-v8a": "arm64"}
MMI = "/priv-app/MMI"


class Refused(Exception):
    pass


def tool(*cmd, ok=(0,)):
    p = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
    if p.returncode not in ok:
        raise Refused(f"{cmd[0]} failed: {p.stdout.strip()[-600:]}")
    return p.stdout


class Image:
    """An ext4 image, through debugfs (no mounting, no root)."""

    def __init__(self, path, tmp):
        self.path, self.tmp = path, tmp

    @staticmethod
    def q(name):
        # debugfs has its own simple quoting; odd names are not worth a guess.
        if re.search(r'["\n\\]', name):
            raise Refused(f"unusual file name: {name!r}")
        return f'"{name}"'

    def run(self, *cmds, write=False):
        script = os.path.join(self.tmp, "cmds")
        with open(script, "w") as f:
            f.write("\n".join(cmds) + "\n")
        out = tool("debugfs", *(["-w"] if write else []), "-f", script, self.path)
        body = "\n".join(l for l in out.splitlines() if not l.startswith(("debugfs", "Allocated inode")))
        if write and body.strip():
            raise Refused("debugfs: " + body.strip()[:600])
        return body

    def ls(self, d):
        """name -> (is directory, size)"""
        found = {}
        for line in self.run(f"ls -p {self.q(d)}").splitlines():
            p = line.split("/")
            if len(p) >= 7 and p[5] not in (".", "..", "") and p[1] != "0":
                found[p[5]] = (int(p[2], 8) & 0o170000 == 0o040000, int(p[6] or 0))
        return found

    def walk(self, d):
        """Everything below d, contents before their folder."""
        for name, (folder, size) in self.ls(d).items():
            path = f"{d.rstrip('/')}/{name}"
            if folder:
                yield from self.walk(path)
            yield path, folder, size

    def read(self, path):
        out = os.path.join(self.tmp, "dump")
        if os.path.exists(out):
            os.remove(out)
        self.run(f"dump {self.q(path)} {self.q(out)}")
        if not os.path.exists(out):
            raise Refused(f"cannot read {path}")
        with open(out, "rb") as f:
            return f.read()

    def label(self, path):
        """The security label (SELinux) as raw bytes."""
        out = os.path.join(self.tmp, "label")
        if os.path.exists(out):
            os.remove(out)
        self.run(f"ea_get -f {self.q(out)} {self.q(path)} security.selinux")
        with open(out, "rb") as f:
            return f.read()

    def field(self, name):
        m = re.search(rf"^{name}:\s*(.+)$", tool("dumpe2fs", "-h", self.path), re.M)
        return m.group(1).strip() if m else ""

    def check(self):
        tool("e2fsck", "-fn", self.path)


def manifest(apk):
    """(package, requested permissions) from an APK's binary manifest."""
    with zipfile.ZipFile(apk) as z:
        d = z.read("AndroidManifest.xml")
    pos, strings, package, asks = struct.unpack_from("<H", d, 2)[0], [], None, []
    while pos + 8 <= len(d):
        kind, head, size = struct.unpack_from("<HHI", d, pos)
        if size < 8:
            break
        if kind == 1 and not strings:
            count, _, flags, start = struct.unpack_from("<IIII", d, pos + 8)
            for i in range(count):
                at = pos + start + struct.unpack_from("<I", d, pos + head + 4 * i)[0]
                if flags & 0x100:
                    at += 2 if d[at] & 0x80 else 1
                    n = d[at]
                    at += 1
                    if n & 0x80:
                        n, at = (n & 0x7F) << 8 | d[at], at + 1
                    strings.append(d[at:at + n].decode("utf-8", "replace"))
                else:
                    n = struct.unpack_from("<H", d, at)[0]
                    at += 2
                    if n & 0x8000:
                        n, at = (n & 0x7FFF) << 16 | struct.unpack_from("<H", d, at)[0], at + 2
                    strings.append(d[at:at + 2 * n].decode("utf-16-le", "replace"))
        elif kind == 0x102:
            tag = strings[struct.unpack_from("<I", d, pos + 20)[0]]
            first, each, count = struct.unpack_from("<HHH", d, pos + 24)
            for i in range(count):
                _, name, raw = struct.unpack_from("<iii", d, pos + 16 + first + each * i)
                value = strings[raw] if raw >= 0 else None
                if tag == "manifest" and strings[name] == "package":
                    package = value
                if tag.startswith("uses-permission") and strings[name] == "name" and value:
                    asks.append(value)
        pos += size
    if not package:
        raise Refused(f"no package name in {apk}")
    return package, sorted(set(asks))


def apps(img):
    """package -> folder (or single file) in the image"""
    found = {}
    for top in ("priv-app", "app", "overlay"):
        if top not in img.ls("/"):
            continue
        for name, (folder, _) in img.ls(f"/{top}").items():
            path = f"/{top}/{name}"
            files = [f"{path}/{f}" for f in img.ls(path) if f.endswith(".apk")] if folder else [path] * name.endswith(".apk")
            for f in files:
                tmp = os.path.join(img.tmp, "app.apk")
                with open(tmp, "wb") as o:
                    o.write(img.read(f))
                try:
                    found[manifest(tmp)[0]] = path
                except (zipfile.BadZipFile, KeyError, Refused) as e:
                    print(f"  not readable, left alone: {f} ({e})")
    return found


def build(src, apk, out, remove, tmp):
    if os.path.exists(out):
        raise Refused(f"{out} exists already")
    package, asks = manifest(apk)
    if package != "com.openlauncher.app":
        raise Refused(f"{apk} is not MMI but {package}")
    bad = remove & NEVER
    if bad:
        raise Refused("the car needs these, they stay: " + ", ".join(sorted(bad)))

    stock = Image(src, tmp)
    if "shared_blocks" in stock.field("Filesystem features"):
        raise Refused("files share blocks in this image: it cannot be changed this way")
    stock.check()
    present = apps(stock)
    for need in ("com.tw.service", "com.tw.reverse"):
        if need not in present:
            raise Refused(f"{need} is not in this image: not this unit's system_tw?")
    if MMI[len("/priv-app/"):] in stock.ls("/priv-app"):
        raise Refused("MMI is in this image already: start from the unit's own copy")
    gone = {p: present[p] for p in remove if p in present}
    keeps = {path for p, path in present.items() if p not in remove}
    shared = [p for p, path in gone.items() if path in keeps]
    if shared:
        raise Refused("folder shared with an app that stays: " + ", ".join(shared))

    # What goes in: MMI, its libraries unpacked (Android does not unpack them for built-in
    # apps), and the permission list. With a strict build a missing entry stops Android from
    # starting, so every permission MMI asks for is listed.
    new = {f"{MMI}/MMI.apk": apk}
    with zipfile.ZipFile(apk) as z:
        abi = next((a for a in ABI if any(n.startswith(f"lib/{a}/") for n in z.namelist())), None)
        for n in z.namelist():
            if abi and n.startswith(f"lib/{abi}/") and n.endswith(".so"):
                local = os.path.join(tmp, "so_" + os.path.basename(n))
                with open(local, "wb") as o:
                    o.write(z.read(n))
                new[f"{MMI}/lib/{ABI[abi]}/{os.path.basename(n)}"] = local
    xml = os.path.join(tmp, "perm.xml")
    with open(xml, "w") as o:
        o.write('<?xml version="1.0" encoding="utf-8"?>\n<permissions>\n    <privapp-permissions package="com.openlauncher.app">\n')
        o.writelines(f'        <permission name="{a}"/>\n' for a in asks if a.startswith("android.permission."))
        o.write("    </privapp-permissions>\n</permissions>\n")
    new["/etc/permissions/privapp-permissions-mmi.xml"] = xml

    like_file = next(p for p, folder, _ in stock.walk(present["com.tw.service"]) if p.endswith(".apk"))
    labels = {False: stock.label(like_file), True: stock.label(present["com.tw.service"])}

    shutil.copyfile(src, out)
    img = Image(out, tmp)
    try:
        cmds = []
        for path in sorted(set(gone.values())):
            top = path.rsplit("/", 1)
            if stock.ls(top[0])[top[1]][0]:
                for p, folder, _ in stock.walk(path):
                    cmds.append(f"{'rmdir' if folder else 'rm'} {img.q(p)}")
                cmds.append(f"rmdir {img.q(path)}")
            else:
                cmds.append(f"rm {img.q(path)}")
        if cmds:
            img.run(*cmds, write=True)

        block = int(img.field("Block size"))
        room = int(img.field("Free blocks")) * block
        need = sum(os.path.getsize(f) + 2 * block for f in new.values())
        if need + (8 << 20) > room:
            raise Refused(f"no room: {need >> 20} MB needed, {room >> 20} MB free")

        folders = []
        for path in new:
            parts = path.split("/")[1:-1]
            for i in range(1, len(parts) + 1):
                d = "/" + "/".join(parts[:i])
                up, name = d.rsplit("/", 1)
                if d not in folders and name not in stock.ls(up or "/"):
                    folders.append(d)
        for folder, items in ((True, [(d, None) for d in folders]), (False, list(new.items()))):
            lab = os.path.join(tmp, f"lab{int(folder)}")
            with open(lab, "wb") as o:
                o.write(labels[folder])
            for path, local in items:
                img.run(f"mkdir {img.q(path)}" if folder else f"write {img.q(local)} {img.q(path)}", write=True)
                img.run(
                    f"sif {img.q(path)} mode {'040755' if folder else '0100644'}",
                    f"sif {img.q(path)} uid 0", f"sif {img.q(path)} gid 0",
                    f"ea_set -f {img.q(lab)} {img.q(path)} security.selinux", write=True)

        # Proof: sound file system, everything new reads back the same, everything old that
        # was not to go is still there with the same size.
        img.check()
        for path, local in new.items():
            with open(local, "rb") as f:
                if img.read(path) != f.read() or img.label(path) != labels[False]:
                    raise Refused(f"{path} does not read back as written")
        gone_paths = tuple(set(gone.values()))
        before = {p: (f, 0 if f else s) for p, f, s in stock.walk("/") if not any(p == g or p.startswith(g + "/") for g in gone_paths)}
        after = {p: (f, 0 if f else s) for p, f, s in img.walk("/") if p not in new and p not in folders}
        if before != after:
            raise Refused("other files changed: " + ", ".join(sorted(set(before.items()) ^ set(after.items()))[0][0:1]))
        if os.path.getsize(out) != os.path.getsize(src):
            raise Refused("the size of the image changed")
    except BaseException:
        os.remove(out)
        raise
    return gone, sorted(p for p in present if p not in remove)


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while b := f.read(1 << 20):
            h.update(b)
    return h.hexdigest()


def main():
    a = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = a.add_subparsers(dest="do", required=True)
    l = sub.add_parser("list")
    l.add_argument("image")
    b = sub.add_parser("build")
    b.add_argument("image")
    b.add_argument("apk")
    b.add_argument("out")
    b.add_argument("--stage", type=int, choices=STAGES, default=1, help="1 unused apps, 2 also those MMI replaces, 3 also Bluetooth")
    b.add_argument("--keep", action="append", default=[], help="leave this package in")
    n = a.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        try:
            if n.do == "list":
                stage = {p: s for s, ps in STAGES.items() for p in ps}
                for p, path in sorted(apps(Image(n.image, tmp)).items()):
                    print(f"{'must stay' if p in NEVER else f'stage {stage[p]}' if p in stage else 'stays':10} {p:36} {path}")
                return
            remove = set().union(*(ps for s, ps in STAGES.items() if s <= n.stage)) - set(n.keep)
            gone, left = build(n.image, n.apk, n.out, remove, tmp)
            print("removed:", *sorted(gone), sep="\n  ")
            print("left in:", *left, sep="\n  ")
            print(f"stock  {sha256(n.image)}\nnew    {sha256(n.out)}")
        except Refused as e:
            sys.exit(f"Stopped, nothing written: {e}")


if __name__ == "__main__":
    main()
