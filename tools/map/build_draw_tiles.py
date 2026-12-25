#!/usr/bin/env python3
"""Turns egypt.mbtiles (OpenMapTiles vector tiles) into egypt-map.mmt: tiles that are ready to draw.

Everything slow is done here once, not in the car: areas are cut into triangles, roads get their
outlines and joins, buildings their walls, and street names the places where they fit. The unit
only inflates a tile and hands it to the graphics chip.

File (little endian):
  0   "MMT1"
  4   u32 tile count n
  8   u32 number of levels, then up to 8 x u32 zoom of each level
  64  n x (u32 key, u32 length, u64 offset), sorted by key; key = level << 28 | x << 14 | y
  ... zlib-compressed tiles

Tile, after inflating:
  u32 x 11: area vertices, area indices, line vertices, line indices, end of the water lines, tunnels and
            ground roads in the line indices, building vertices, building indices, label count, text bytes
  area vertices      i16 x, i16 y, u8 kind, 3 x 0
  area indices       u16
  line vertices      i16 x, i16 y, i8 nx, i8 ny (offset / 48), u8 kind, u8 0
  line indices       u16  (water lines, tunnels, ground roads, bridges; each sorted thin to thick)
  building vertices  i16 x, i16 y, u8 height (m), u8 shade, u16 0
  building indices   u16, in batches: building vertices come in blocks of 65532, and the indices of block n
                     are counted from its start; u32 batch count and u32 end of each batch follow the indices
  labels             i16 x, i16 y, u8 type, u8 kind, u8 rank, u8 0, i16 angle (deg x 64), u16 straight length,
                     u32 text offset, u16 length of the local name, u16 length of the English name
  text               UTF-8
  Every section is padded to 4 bytes. Coordinates: 0..4096 across the tile, y down.
  To pack well, vertices are stored field by field (all x, all y, ...) with x and y as differences from the
  vertex before; indices are differences from the index before (both 16 bit, wrapping).

Usage: build_draw_tiles.py egypt.mbtiles egypt-map.mmt [min_lon,min_lat,max_lon,max_lat]
"""
import gzip
import math
import multiprocessing as mp
import re
import sqlite3
import struct
import sys
import time
import zlib

import mapbox_earcut as earcut
import mapbox_vector_tile
import numpy as np

LEVELS = [14, 12, 10, 7]
EXTENT = 4096

# Kinds are shared with the app (MapStyle.kt). Areas are drawn in this order.
AREA = {k: i for i, k in enumerate([
    "sand", "farmland", "built", "industrial", "military", "cemetery", "school", "hospital",
    "grass", "park", "wood", "wetland", "pitch", "airport", "parking", "plaza", "water",
])}
LINE = {k: i for i, k in enumerate([
    "stream", "canal", "river", "path", "rail", "service", "minor", "tertiary", "secondary", "primary", "trunk", "motorway",
    "tertiary_link", "secondary_link", "primary_link", "trunk_link", "motorway_link", "runway", "border",
])}
# Thin to thick, so big roads lie over small ones.
LINE_ORDER = {k: i for i, k in enumerate([
    "border", "stream", "canal", "river", "path", "rail", "service", "runway", "minor", "tertiary_link", "tertiary",
    "secondary_link", "secondary", "primary_link", "primary", "trunk_link", "trunk", "motorway_link", "motorway",
])}
PLACE, ROAD, POI, WATER, SHIELD = range(5)
PLACE_KIND = {"city": 0, "town": 1, "suburb": 2, "village": 3, "quarter": 4, "neighbourhood": 4, "hamlet": 5, "island": 3}
POI_KIND = {
    "fuel": 0, "parking": 1, "hospital": 2, "police": 3, "mosque": 4, "church": 5, "mall": 6, "airport": 7,
    "railway": 8, "museum": 9, "stadium": 10, "attraction": 11, "university": 12, "lodging": 13, "cinema": 14,
    "restaurant": 15, "cafe": 16, "charging": 17,
}


def area_kind(layer, p, z):
    c, s = p.get("class"), p.get("subclass")
    if layer == "water":
        return None if c == "swimming_pool" and z < 14 else "water"
    if layer == "landcover":
        if s in ("park", "garden", "golf_course", "recreation_ground", "village_green"):
            return "park"
        return {"grass": "grass", "wood": "wood", "farmland": "farmland", "wetland": "wetland", "sand": "sand"}.get(c)
    if layer == "landuse":
        return {
            "residential": "built", "suburb": "built", "quarter": "built", "neighbourhood": "built", "commercial": "built", "retail": "built",
            "industrial": "industrial", "railway": "industrial", "quarry": "industrial", "garages": "industrial",
            "military": "military", "cemetery": "cemetery", "hospital": "hospital",
            "school": "school", "university": "school", "college": "school", "kindergarten": "school", "library": "school",
            "pitch": "pitch", "stadium": "pitch", "track": "pitch", "playground": "park", "zoo": "park", "theme_park": "park",
        }.get(c)
    if layer == "aeroway" and c in ("aerodrome", "apron", "runway", "taxiway", "helipad"):
        return "airport"
    if layer == "transportation" and c in ("path", "pier", "bridge"):
        return "plaza"
    return None


def line_kind(p, z):
    c = p.get("class", "")
    if c.endswith("_construction"):
        return None
    link = p.get("ramp") == 1
    if c in ("motorway", "trunk", "primary", "secondary", "tertiary"):
        return c + ("_link" if link else "")
    if c in ("minor", "busway"):
        return "minor"
    if c in ("service", "track", "raceway"):
        return "service"
    if c == "path":
        return "path"
    if c in ("rail", "transit"):
        return "rail"
    return None


# ── Geometry ────────────────────────────────────────────────────────────────

def ring_area(r):
    x, y = r[:, 0].astype(np.int64), r[:, 1].astype(np.int64)
    return float(np.sum(x[:-1] * y[1:] - x[1:] * y[:-1])) / 2


def clean(points):
    a = np.asarray(points, dtype=np.int32)
    if len(a) < 2:
        return a
    keep = np.ones(len(a), bool)
    keep[1:] = np.any(a[1:] != a[:-1], axis=1)
    return a[keep]


def polygons(geom):
    """GeoJSON polygon or multipolygon -> lists of closed rings."""
    if geom["type"] == "Polygon":
        yield geom["coordinates"]
    elif geom["type"] == "MultiPolygon":
        yield from geom["coordinates"]


def lines(geom):
    if geom["type"] == "LineString":
        yield geom["coordinates"]
    elif geom["type"] == "MultiLineString":
        yield from geom["coordinates"]


class Mesh:
    """Vertices (8 bytes each) with one list of indices per draw order."""

    lost = 0  # shapes that did not fit in a full tile

    def __init__(self):
        self.v = []
        self.n = 0
        self.i = {}

    def add(self, verts, idx, order):
        if self.n + len(verts) > 65535:
            Mesh.lost += 1
            return False
        self.v.append(verts)
        self.i.setdefault(order, []).append(np.asarray(idx, dtype=np.uint32) + self.n)
        self.n += len(verts)
        return True

    def vertices(self):
        return packed(np.concatenate(self.v)) if self.v else b""

    def indices(self, orders=None):
        parts = [p for o in sorted(self.i) if orders is None or orders(o) for p in self.i[o]]
        return np.concatenate(parts).astype(np.uint16) if parts else np.zeros(0, np.uint16)


def deltas(a):
    a = np.asarray(a, dtype=np.uint16)
    return np.diff(a, prepend=np.uint16(0)).astype("<u2").tobytes()


def packed(v):
    """Field by field; positions as differences."""
    return b"".join(deltas(v[n]) if n in ("x", "y") else v[n].tobytes() for n in v.dtype.names)


AREA_DT = np.dtype([("x", "<i2"), ("y", "<i2"), ("k", "u1"), ("p", "u1"), ("q", "<u2")])
LINE_DT = np.dtype([("x", "<i2"), ("y", "<i2"), ("nx", "i1"), ("ny", "i1"), ("k", "u1"), ("p", "u1")])
BLD_DT = np.dtype([("x", "<i2"), ("y", "<i2"), ("h", "u1"), ("s", "u1"), ("p", "<u2")])
LABEL = struct.Struct("<hhBBBBhHIHH")


def triangulate(rings):
    rs = []
    for r in rings:
        a = clean(r)
        if len(a) > 1 and np.array_equal(a[0], a[-1]):
            a = a[:-1]
        if len(a) >= 3:
            rs.append(a)
        elif not rs:
            return None, None
    if not rs:
        return None, None
    v = np.concatenate(rs)
    ends = np.cumsum([len(r) for r in rs]).astype(np.uint32)
    return v, earcut.triangulate_float64(v.astype(np.float64), ends)


def add_area(mesh, rings, kind, min_area):
    outer = clean(rings[0])
    if len(outer) < 4 or abs(ring_area(outer)) < min_area:
        return
    v, idx = triangulate(rings)
    if v is None or len(idx) == 0:
        return
    out = np.zeros(len(v), AREA_DT)
    out["x"], out["y"], out["k"] = v[:, 0], v[:, 1], AREA[kind]
    mesh.add(out, idx, AREA[kind])


S = 48.0  # normals are stored x 48, so a joint may reach 2.6 times the half width


def add_line(mesh, pts, kind, group, caps):
    """A road as triangles: two edges with sharp bends beveled, half-round ends."""
    p = clean(pts).astype(np.float64)
    if len(p) < 2:
        return
    d = np.diff(p, axis=0)
    ln = np.hypot(d[:, 0], d[:, 1])
    d /= ln[:, None]
    nrm = np.stack([-d[:, 1], d[:, 0]], axis=1)
    vs, idx = [], []
    steps = 4 if LINE_ORDER[kind] >= LINE_ORDER["tertiary"] else 3

    def vert(i, nx, ny):
        vs.append((p[i, 0], p[i, 1], nx, ny))
        return len(vs) - 1

    def cap(i, dx, dy, a, b):
        # Half circle in a few steps, from edge a round to edge b.
        nx, ny = -dy, dx
        prev = a
        for s in range(1, steps):
            t = math.pi * s / steps
            cur = vert(i, nx * math.cos(t) + dx * math.sin(t), ny * math.cos(t) + dy * math.sin(t))
            idx.extend((prev, cur, b))
            prev = cur

    left = vert(0, *nrm[0])
    right = vert(0, *(-nrm[0]))
    if caps:
        cap(0, -d[0, 0], -d[0, 1], right, left)
    for s in range(len(d)):
        last = s == len(d) - 1
        if last:
            l2, r2 = vert(s + 1, *nrm[s]), vert(s + 1, *(-nrm[s]))
            idx += [left, right, l2, right, r2, l2]
            if caps:
                cap(s + 1, d[s, 0], d[s, 1], l2, r2)
            break
        a, b = nrm[s], nrm[s + 1]
        m = a + b
        q = float(m @ m)
        # Miter length: 2/|a+b|. Up to ~75 degrees one shared corner, otherwise a bevel.
        if q > 0.85:
            m = m * (2.0 / q)
            l2, r2 = vert(s + 1, *m), vert(s + 1, *(-m))
            idx += [left, right, l2, right, r2, l2]
            left, right = l2, r2
        else:
            l2, r2 = vert(s + 1, *a), vert(s + 1, *(-a))
            idx += [left, right, l2, right, r2, l2]
            l3, r3 = vert(s + 1, *b), vert(s + 1, *(-b))
            c = vert(s + 1, 0.0, 0.0)
            idx += [l2, c, l3, r2, r3, c]
            left, right = l3, r3
    v = np.asarray(vs)
    out = np.zeros(len(v), LINE_DT)
    out["x"], out["y"] = v[:, 0], v[:, 1]
    out["nx"], out["ny"] = np.clip(np.round(v[:, 2] * S), -127, 127), np.clip(np.round(v[:, 3] * S), -127, 127)
    out["k"] = LINE[kind]
    mesh.add(out, idx, group * 100 + LINE_ORDER[kind])


def simplify(a, tol):
    """Drops corners of a closed ring that lie on the line between their neighbours."""
    while len(a) > 4:
        p = a[:-1].astype(np.float64)
        before, after = np.roll(p, 1, 0), np.roll(p, -1, 0)
        c = after - before
        off = np.abs(c[:, 0] * (p[:, 1] - before[:, 1]) - c[:, 1] * (p[:, 0] - before[:, 0])) / np.maximum(np.hypot(c[:, 0], c[:, 1]), 1e-6)
        drop = off < tol
        drop[1:] &= ~drop[:-1]  # never two neighbours in one round
        drop[0] = drop[0] and not drop[-1]
        if not drop.any() or len(p) - drop.sum() < 3:
            break
        q = a[:-1][~drop]
        a = np.concatenate([q, q[:1]])
    return a


class Buildings:
    BLOCK = 65532

    def __init__(self):
        self.v, self.i, self.ends = [], [], []
        self.n = 0      # vertices in all full blocks and this one
        self.used = 0   # vertices in this block
        self.count = 0

    def add(self, rings, height, min_area):
        rs = []
        for k, r in enumerate(rings):
            a = clean(r)
            if len(a) < 4 or abs(ring_area(a)) < (min_area if k == 0 else 40):
                if k == 0:
                    return
                continue
            rs.append(simplify(a, 1.6))
        v, idx = triangulate(rs)
        if v is None or len(idx) == 0:
            return
        h = int(min(max(height, 6), 250))
        rows = [np.column_stack([v[:, 0], v[:, 1], np.full(len(v), h), np.full(len(v), 255)])]
        ind = [np.asarray(idx, np.int64)]
        n = len(v)
        for a in rs:
            p, q = a[:-1], a[1:]
            d = (q - p).astype(np.float64)
            # Light from the north-west: walls get a shade by the way they face.
            shade = (110 + 70 * np.abs(d[:, 1]) / np.maximum(np.hypot(d[:, 0], d[:, 1]), 1e-6)).astype(np.int64)
            m = len(p)
            w = np.zeros((m, 4, 4), np.int64)
            w[:, 0, :2] = w[:, 3, :2] = p
            w[:, 1, :2] = w[:, 2, :2] = q
            w[:, 2:, 2] = h
            w[:, :, 3] = shade[:, None]
            rows.append(w.reshape(-1, 4))
            ind.append((np.arange(m)[:, None] * 4 + np.array([0, 1, 2, 0, 2, 3]) + n).ravel())
            n += m * 4
        if n > 20000:
            return
        if self.used + n > self.BLOCK:
            self.close()
        self.v.append(np.concatenate(rows))
        ind = np.concatenate(ind) + self.used
        self.i.append(ind)
        self.count += len(ind)
        self.used += n
        self.n += n

    def close(self):
        fill = self.BLOCK - self.used
        self.v.append(np.zeros((fill, 4), np.int64))
        self.n += fill
        self.used = 0
        self.ends.append(self.count)

    def finish(self):
        if not self.v:
            return b"", b"", b"", 0, 0
        self.ends.append(self.count)
        a = np.concatenate(self.v)
        out = np.zeros(len(a), BLD_DT)
        out["x"], out["y"], out["h"], out["s"] = a[:, 0], a[:, 1], a[:, 2], a[:, 3]
        return packed(out), deltas(np.concatenate(self.i)), struct.pack(f"<{1 + len(self.ends)}I", len(self.ends), *self.ends), len(a), self.count


# ── Names ───────────────────────────────────────────────────────────────────

ARABIC = re.compile("[\u0600-\u06ff]")


def names(p):
    local = (p.get("name:ar") or p.get("name") or "").strip()
    en = (p.get("name:en") or "").strip()
    if not en:
        n = (p.get("name") or "").strip()
        en = n if n and not ARABIC.search(n) else ""
    return local[:80], en[:80]


def road_anchors(pts, metres_per_unit):
    """Places on a street where a name fits, on stretches that are nearly straight: (x, y, angle, length)."""
    p = clean(pts).astype(np.float64)
    if len(p) < 2:
        return
    seg = np.hypot(*np.diff(p, axis=0).T)
    cum = np.concatenate([[0], np.cumsum(seg)])
    total = cum[-1]
    step = 330 / metres_per_unit

    def at(s):
        i = min(int(np.searchsorted(cum, s, side="right")) - 1, len(seg) - 1)
        i = max(i, 0)
        t = (s - cum[i]) / (seg[i] or 1)
        return p[i] + (p[i + 1] - p[i]) * min(max(t, 0), 1)

    count = max(1, int(total // step))
    for k in range(count):
        s = total * (k + 0.5) / count
        c = at(s)
        if not (0 <= c[0] < EXTENT and 0 <= c[1] < EXTENT):
            continue
        best = None
        for half_m in (40, 70, 110, 170, 260, 400):
            half = half_m / metres_per_unit
            if s - half < 0 or s + half > total:
                break
            a, b = at(s - half), at(s + half)
            chord = b - a
            cl = math.hypot(*chord)
            if cl < half * 1.94:
                break
            # The middle must lie on the line between the ends, or the name leaves the road.
            off = abs(chord[0] * (c[1] - a[1]) - chord[1] * (c[0] - a[0])) / cl
            if off * metres_per_unit > 2 + half_m * 0.05:
                break
            best = (chord, cl)
        if best:
            chord, cl = best
            yield c[0], c[1], math.degrees(math.atan2(chord[1], chord[0])), cl


def poi_kind(p):
    c, s = p.get("class"), p.get("subclass")
    if c == "fuel" or s == "fuel":
        return "fuel"
    if s == "charging_station":
        return "charging"
    if c == "parking":
        return "parking"
    if c == "hospital" and s in ("hospital", "clinic"):
        return "hospital"
    if c == "place_of_worship":
        return "church" if s == "christian" else "mosque" if s == "muslim" else None
    if c == "shop" and s in ("mall", "department_store") or s == "supermarket":
        return "mall"
    if c == "railway" and s in ("station", "subway", "halt", "tram_stop"):
        return "railway"
    if c == "attraction":
        return "attraction"
    if c in ("police", "museum", "stadium", "lodging", "cinema", "restaurant", "cafe"):
        return c
    if c == "college" or s == "university":
        return "university"
    return None


# ── One tile ────────────────────────────────────────────────────────────────

def pad(b):
    return b + b"\0" * (-len(b) % 4)


def convert(data, level, x, y):
    z = LEVELS[level]
    t = mapbox_vector_tile.decode(gzip.decompress(data) if data[:2] == b"\x1f\x8b" else data, default_options={"y_coord_down": True})
    lat = math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * (y + 0.5) / 2 ** z))))
    mpu = 40075016.7 * math.cos(math.radians(lat)) / 2 ** z / EXTENT
    areas, roads, blds = Mesh(), Mesh(), Buildings()
    labels, text = [], bytearray()

    def label(px, py, typ, kind, rank, local, en, angle=0.0, length=0.0):
        if not local and not en:
            return
        lb, eb = local.encode(), en.encode()
        labels.append((rank, LABEL.pack(int(px), int(py), typ, kind, min(rank, 255), 0, int(angle * 64), int(min(length, 65535)), len(text), len(lb), len(eb))))
        text.extend(lb + eb)

    def inside(c):
        return 0 <= c[0] < EXTENT and 0 <= c[1] < EXTENT

    min_area = 40 if z == 14 else 160
    for layer in ("landuse", "landcover", "aeroway", "water", "transportation"):
        for f in t.get(layer, {}).get("features", ()):
            k = area_kind(layer, f["properties"], z)
            if k is None:
                continue
            for rings in polygons(f["geometry"]):
                add_area(areas, rings, k, min_area)

    # Lines: 0 water, 1 tunnels, 2 on the ground, 3 bridges (thick roads first, so a full tile loses paths).
    todo = []
    for f in t.get("waterway", {}).get("features", ()):
        p = f["properties"]
        k = {"river": "river", "canal": "canal", "stream": "stream", "drain": "stream", "ditch": "stream"}.get(p.get("class"))
        if k and p.get("brunnel") != "tunnel" and (z == 14 or k != "stream"):
            todo.append((0, k, f["geometry"]))
    for f in t.get("transportation", {}).get("features", ()):
        p = f["properties"]
        k = line_kind(p, z)
        if k is None or (z < 14 and k in ("path", "service", "minor")) or (z < 10 and k in ("tertiary", "tertiary_link", "secondary_link")):
            continue
        todo.append(({"tunnel": 1, "bridge": 3}.get(p.get("brunnel"), 2) if z >= 12 else 2, k, f["geometry"]))
    for f in t.get("aeroway", {}).get("features", ()):
        if f["properties"].get("class") in ("runway", "taxiway"):
            todo.append((2, "runway", f["geometry"]))
    for f in t.get("boundary", {}).get("features", ()):
        p = f["properties"]
        if p.get("admin_level") == 2 and not p.get("maritime"):
            todo.append((0, "border", f["geometry"]))
    todo.sort(key=lambda a: -LINE_ORDER[a[1]])
    for group, k, g in todo:
        for ls in lines(g):
            add_line(roads, ls, k, group, caps=z == 14 and k not in ("path", "rail", "border", "stream"))

    if z == 14:
        for f in t.get("building", {}).get("features", ()):
            p = f["properties"]
            if p.get("hide_3d"):
                continue
            for rings in polygons(f["geometry"]):
                blds.add(rings, float(p.get("render_height") or 0), 150)

    for f in t.get("place", {}).get("features", ()):
        p, g = f["properties"], f["geometry"]
        k = PLACE_KIND.get(p.get("class"))
        if k is None or g["type"] != "Point" or not inside(g["coordinates"]):
            continue
        base = {0: 0, 1: 20, 2: 40, 3: 45, 4: 60, 5: 80}[k]
        rank = base + min(int(p.get("rank") or 15), 19)
        label(*g["coordinates"], PLACE, 0 if p.get("capital") == 2 and k == 0 else k, 0 if p.get("capital") == 2 else rank, *names(p))
    for f in t.get("water_name", {}).get("features", ()):
        g = f["geometry"]
        if g["type"] == "Point" and inside(g["coordinates"]):
            label(*g["coordinates"], WATER, 0, 50, *names(f["properties"]))
    seen_refs = {}
    for f in t.get("transportation_name", {}).get("features", ()):
        p = f["properties"]
        c = p.get("class", "")
        k = {"motorway": 11, "trunk": 10, "primary": 9, "secondary": 8, "tertiary": 7, "minor": 6, "service": 5}.get(c)
        if k is None or p.get("subclass") == "junction" or (z < 14 and k < 8) or (z < 12 and k < 10):
            continue
        local, en = names(p)
        ref = str(p.get("ref") or "")
        for ls in lines(f["geometry"]):
            for ax, ay, ang, ln in road_anchors(ls, mpu if z == 14 else mpu / (4 if z == 12 else 16)):
                label(ax, ay, ROAD, k, 100 + (11 - k) * 10, local, en, ang, ln)
            if ref and len(ref) <= 6 and k >= 8 and seen_refs.get(ref, 0) < 2:
                q = clean(ls)
                m = q[len(q) // 2]
                if inside(m):
                    seen_refs[ref] = seen_refs.get(ref, 0) + 1
                    label(m[0], m[1], SHIELD, k, 90, ref, ref)
    if z == 14:
        for f in t.get("poi", {}).get("features", ()):
            p, g = f["properties"], f["geometry"]
            k = poi_kind(p)
            if k is None or g["type"] != "Point" or not inside(g["coordinates"]):
                continue
            order = {"fuel": 150, "charging": 150, "hospital": 155, "railway": 155, "airport": 150, "mall": 160, "police": 165, "stadium": 160, "museum": 165, "attraction": 165, "university": 165}
            local, en = names(p)
            if not local and not en and k not in ("fuel", "parking", "mosque", "charging"):
                continue
            if not local and not en:
                # Useful without a name too: shown as an icon alone.
                local = en = " "
            label(*g["coordinates"], POI, POI_KIND[k], min(order.get(k, 180) + min(int(p.get("rank") or 40), 60) // 2, 254), local, en)

    labels.sort(key=lambda a: a[0])
    labels = labels[:600]
    if not (areas.n or roads.n or blds.n or labels):
        return None
    ai = areas.indices()
    groups = [roads.indices(lambda o, g=g: o // 100 == g) for g in range(4)]
    li = np.concatenate(groups)
    bv, bi, batches, bn, bc = blds.finish()
    # ends of water lines, tunnels and ground roads; bridges are the rest.
    ends = np.cumsum([len(g) for g in groups])
    head = struct.pack("<11I", areas.n, len(ai), roads.n, len(li), ends[0], ends[1], ends[2], bn, bc, len(labels), len(text))
    body = head + b"".join(pad(b) for b in (
        areas.vertices(), deltas(ai), roads.vertices(), deltas(li), bv, bi, batches,
        b"".join(l for _, l in labels), bytes(text),
    ))
    return zlib.compress(body, 7)


def work(job):
    src, level, rows = job
    db = sqlite3.connect(f"file:{src}?mode=ro", uri=True)
    z = LEVELS[level]
    out = []
    for x, y in rows:
        r = db.execute("SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=?", (z, x, 2 ** z - 1 - y)).fetchone()
        blob = convert(r[0], level, x, y) if r else None
        if blob:
            out.append(((level << 28) | (x << 14) | y, blob))
    lost, Mesh.lost = Mesh.lost, 0
    return out, lost


def main(src, dst, bbox=None):
    t0 = time.time()
    db = sqlite3.connect(f"file:{src}?mode=ro", uri=True)
    jobs = []
    for level, z in enumerate(LEVELS):
        n = 2 ** z
        sql = "SELECT tile_column, tile_row FROM tiles WHERE zoom_level=?"
        arg = [z]
        if bbox:
            w, s, e, nn = bbox
            tx = lambda lon: int((lon + 180) / 360 * n)
            ty = lambda lat: int((1 - math.asinh(math.tan(math.radians(lat))) / math.pi) / 2 * n)
            sql += " AND tile_column BETWEEN ? AND ? AND tile_row BETWEEN ? AND ?"
            arg += [tx(w), tx(e), n - 1 - ty(s), n - 1 - ty(nn)]
        rows = [(x, n - 1 - r) for x, r in db.execute(sql, arg)]
        step = 40 if bbox else 400
        for i in range(0, len(rows), step):
            jobs.append((src, level, rows[i:i + step]))
    tiles, lost = [], 0
    with mp.Pool() as pool:
        for part, n in pool.imap_unordered(work, jobs):
            tiles += part
            lost += n
    tiles.sort(key=lambda a: a[0])
    with open(dst, "wb") as f:
        f.write(struct.pack("<4sII", b"MMT1", len(tiles), len(LEVELS)) + struct.pack("<8I", *(LEVELS + [0] * (8 - len(LEVELS)))))
        f.write(b"\0" * (64 - f.tell()))
        # Tiles with the same content (open desert, open sea) are stored once.
        at = 64 + 16 * len(tiles)
        index, blobs, known = [], [], {}
        for key, blob in tiles:
            off = known.get(blob)
            if off is None:
                off = known[blob] = at
                blobs.append(blob)
                at += len(blob)
            index.append(struct.pack("<IIQ", key, len(blob), off))
        f.write(b"".join(index))
        for b in blobs:
            f.write(b)
    big = max(tiles, key=lambda a: len(a[1])) if tiles else (0, b"")
    if lost:
        print(f"WARNING: {lost} shapes left out of tiles that were full")
    print(f"{len(tiles)} tiles, {len(blobs)} different, {at / 1e6:.1f} MB, biggest {len(big[1]) / 1e3:.0f} kB, {time.time() - t0:.0f} s")
    for level, z in enumerate(LEVELS):
        ts = [len(b) for k, b in tiles if k >> 28 == level]
        print(f"  zoom {z}: {len(ts)} tiles, {sum(ts) / 1e6:.1f} MB")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2], [float(v) for v in sys.argv[3].split(",")] if len(sys.argv) > 3 else None)
