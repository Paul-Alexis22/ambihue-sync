#!/usr/bin/env python3
"""ambihue – mirror a Philips Ambilight TV onto Philips Hue lights (Entertainment streaming).

  python3 ambihue.py setup     # find + pair TV and Hue bridge, pick entertainment area -> config.json
  python3 ambihue.py run       # start syncing (Ctrl+C to stop)
  python3 ambihue.py areas     # list entertainment areas and channel positions
"""
import json
import math
import os
import signal
import sys
import time

import philips_tv
import hue

HERE = os.path.dirname(os.path.abspath(__file__))
CONFIG_FILE = os.path.join(HERE, "config.json")

DEFAULTS = {
    "tv_host": None,
    "bridge_ip": None,
    "entertainment_id": None,
    "fps": 25,
    "smoothing_ms": 300,        # time constant of colour fades (0 = instant)
    "scene_cut": 0.35,          # colour jump (0..1) that counts as a scene change -> fade 4x faster
    "spread": 0.45,             # spatial blur between Ambilight zones (screen half-widths)
    "brightness": 1.0,
    "white_brightness": None,   # brightness for white/grey (None = same as brightness; e.g. 0.3 dims whites only)
    "saturation": 1.0,          # >1 more vivid, <1 more pastel
    "gamma": 1.0,
    "source": "auto",           # auto | processed | measured
    "bottom_fill": "top",       # TVs without bottom LEDs: "top" (columns from top edge) | "sides"
    "right_zero_at_bottom": True,
    "top_zero_at_left": True,
    # per-light geometry overrides, keyed by Hue light name, e.g.
    # "Sideboard": {"width_ratio": 1.4, "v": -1.15}  -> strip 1.4x as wide as the TV, just below it
    "lights": {},
}


def load_config():
    cfg = dict(DEFAULTS)
    if os.path.exists(CONFIG_FILE):
        with open(CONFIG_FILE) as f:
            cfg.update(json.load(f))
    return cfg


def save_config(cfg):
    with open(CONFIG_FILE, "w") as f:
        json.dump(cfg, f, indent=2)


# ---------------------------------------------------------------- discovery
def discover_tvs(timeout=4):
    """Philips Google/Android TVs advertise _googlecast with md='Philips ...'."""
    try:
        from zeroconf import Zeroconf, ServiceBrowser
    except ImportError:
        return []
    found = {}

    class L:
        def add_service(self, zc, t, name):
            info = zc.get_service_info(t, name)
            if not info or not info.parsed_addresses():
                return
            props = {k.decode(): (v or b"").decode(errors="ignore") for k, v in info.properties.items()}
            if "philips" in (props.get("md", "") + name).lower():
                found[info.parsed_addresses()[0]] = props.get("fn") or name

        update_service = remove_service = lambda *a: None

    zc = Zeroconf()
    ServiceBrowser(zc, "_googlecast._tcp.local.", L())
    time.sleep(timeout)
    zc.close()
    return list(found.items())


# ---------------------------------------------------------------- geometry
def zone_positions(topology, cfg):
    """Return {(side, index): (u, v)} in screen space: u -1 left .. 1 right, v -1 bottom .. 1 top."""
    pos = {}
    nl, nt, nr, nb = (int(topology.get(k, 0)) for k in ("left", "top", "right", "bottom"))
    for i in range(nl):  # left: 0 = bottom
        pos[("left", i)] = (-1.0, -1 + (2 * i + 1) / nl)
    for i in range(nt):
        u = -1 + (2 * i + 1) / nt
        pos[("top", i)] = (u if cfg["top_zero_at_left"] else -u, 1.0)
    for i in range(nr):
        v = -1 + (2 * i + 1) / nr
        pos[("right", i)] = (1.0, v if cfg["right_zero_at_bottom"] else -v)
    for i in range(nb):  # bottom: assume 0 = right (Philips convention, clockwise)
        pos[("bottom", i)] = (1 - (2 * i + 1) / nb, -1.0)
    return pos


def add_virtual_bottom(zones, n=15):
    """TVs without bottom LEDs: add virtual bottom samples, coloured by interpolating the lowest side zones."""
    if any(k[0] == "bottom" for k in zones):
        return zones
    z = dict(zones)
    for i in range(n):
        z[("vbottom", i)] = (-1 + (2 * i + 1) / n, -1.0)
    for i, u in enumerate((-1.3, -1.6, -1.9)):  # beyond the TV edges: side colour
        z[("vbottom", n + 2 * i)] = (u, -1.0)
        z[("vbottom", n + 2 * i + 1)] = (-u, -1.0)
    return z


def channel_points(channels, names, cfg):
    """Screen position (u, v) for each Hue channel. Hue: x -1 left .. 1 right, z -1 floor .. 1 ceiling.
    Lights listed in cfg['lights'] get custom geometry (e.g. a strip wider than the TV)."""
    pts = {ch["channel_id"]: [(ch["position"]["x"], ch["position"]["z"], 1.0)] for ch in channels}
    by_light = {}
    for ch in channels:
        by_light.setdefault(names.get(ch["channel_id"]), []).append(ch["channel_id"])
    for name, ov in cfg.get("lights", {}).items():
        cids = sorted(by_light.get(name, []), key=lambda c: pts[c][0][0])
        if not cids:
            continue
        if ov.get("reverse"):
            cids.reverse()
        if "strip_length_m" in ov and "image_span_m" in ov:
            r = ov["strip_length_m"] / ov["image_span_m"]
        else:
            r = ov.get("width_ratio", 1.0)
        fade = ov.get("edge_fade", False)
        n = len(cids)
        for i, cid in enumerate(cids):
            # each channel lights a physical span of the strip: sample that span, not just its centre
            a0, a1 = -r + 2 * i * r / n, -r + 2 * (i + 1) * r / n
            v = ov.get("v", pts[cid][0][1])
            samples = []
            for j in range(7):
                u = a0 + (a1 - a0) * (j + 0.5) / 7
                if abs(u) > 1 and r > 1:
                    # beyond the picture: carry the edge colour, optionally fading to black at the strip end
                    f = max(0.0, 1 - (abs(u) - 1) / (r - 1)) if fade else 1.0
                    samples.append((math.copysign(1.0, u), v, f))
                else:
                    samples.append((u, v, 1.0))
            pts[cid] = samples
    return pts


def build_mapping(points, zones, spread):
    """Gaussian weights over all zones -> soft transitions between neighbouring zones."""
    mapping = {}
    for cid, samples in points.items():
        acc = {}
        for cx, cz, gain in samples:
            w = [(math.exp(-((cx - u) ** 2 + (cz - v) ** 2) / (2 * spread ** 2)), key) for key, (u, v) in zones.items()]
            s = sum(x for x, _ in w) or 1
            for x, key in w:
                acc[key] = acc.get(key, 0) + gain * x / s / len(samples)
        mapping[cid] = [(x, key) for key, x in acc.items() if x > 0.01]
    return mapping


def _top_at(cols, zones, u):
    """Colour of the top edge at horizontal position u (linear interpolation between top zones)."""
    tops = sorted((zones[k][0], cols[k]) for k in cols if k[0] == "top" and k in zones)
    if not tops:
        return None
    if u <= tops[0][0]:
        return tops[0][1]
    for (u0, c0), (u1, c1) in zip(tops, tops[1:]):
        if u <= u1:
            t = (u - u0) / (u1 - u0)
            return tuple(c0[i] * (1 - t) + c1[i] * t for i in range(3))
    return tops[-1][1]


def fill_virtual(cols, zones, mode="top"):
    """No bottom LEDs on this TV: synthesise a bottom row.
    mode 'top':   horizontal colour distribution from the top edge (columns match the picture),
                  blended into the lowest side zones towards the corners.
    mode 'sides': plain gradient between bottom-left and bottom-right."""
    lo_l, lo_r = cols.get(("left", 0)), cols.get(("right", 0))
    if lo_l is None or lo_r is None:
        return cols
    for key, (u, v) in zones.items():
        if key[0] != "vbottom":
            continue
        t = (u + 1) / 2
        side = tuple(lo_l[i] * (1 - t) + lo_r[i] * t for i in range(3))
        top = _top_at(cols, zones, u) if mode == "top" else None
        if top is None:
            cols[key] = side
        else:
            e = min(1.0, abs(u)) ** 4  # corners -> side colour, centre -> top column colour
            cols[key] = tuple(side[i] * e + top[i] * (1 - e) for i in range(3))
    return cols


def adjust(c, cfg):
    r, g, b = c
    if cfg["saturation"] != 1.0:
        y = 0.2126 * r + 0.7152 * g + 0.0722 * b
        r, g, b = (y + (x - y) * cfg["saturation"] for x in (r, g, b))
    r, g, b = (max(0.0, min(1.0, x)) ** cfg["gamma"] for x in (r, g, b))
    wb = cfg["brightness"] if cfg.get("white_brightness") is None else cfg["white_brightness"]
    hi = max(r, g, b)
    w = min(r, g, b) / hi if hi > 0 else 0.0
    gain = cfg["brightness"] * (1.0 - w) + wb * w
    return (r * gain, g * gain, b * gain)


# ---------------------------------------------------------------- colour source
def flatten(layer):
    out = {}
    for side, zs in (layer or {}).get("layer1", {}).items():
        for i, c in zs.items():
            out[(side, int(i))] = (c["r"] / 255, c["g"] / 255, c["b"] / 255)
    return out


_auto = {"use_measured_until": 0.0}


def read_colours(tv, source):
    if source == "auto" and time.time() < _auto["use_measured_until"]:
        source = "measured"
    elif source in ("auto", "processed"):
        s, r = tv.get("ambilight/processed")
        cols = flatten(r) if s == 200 and isinstance(r, dict) else {}
        if source == "processed" or any(sum(c) > 0.01 for c in cols.values()):
            return cols, "processed"
        _auto["use_measured_until"] = time.time() + 3  # Ambilight off: re-check processed every 3 s
    s, r = tv.get("ambilight/measured")
    return (flatten(r) if s == 200 and isinstance(r, dict) else {}), "measured"


# ---------------------------------------------------------------- commands
def cmd_setup():
    cfg = load_config()
    # TV
    if not os.path.exists(philips_tv.CRED_FILE):
        host = sys.argv[2] if len(sys.argv) > 2 else None
        if not host:
            tvs = discover_tvs()
            print("Philips TVs found:", tvs)
            host = tvs[0][0] if tvs else input("TV IP address: ").strip()
        philips_tv.pair_request(host)
        pin = input("PIN shown on the TV: ").strip()
        philips_tv.pair_grant(pin)
    tvc = json.load(open(philips_tv.CRED_FILE))
    cfg["tv_host"] = tvc["host"]
    # Hue
    if not os.path.exists(hue.HUE_CRED_FILE):
        ip = hue.discover_bridge() or input("Hue bridge IP: ").strip()
        print(f"Hue bridge {ip}: press the round link button on the bridge now…")
        if not hue.pair_bridge(ip, wait=90):
            sys.exit("Link button was not pressed in time.")
    b = hue.load_bridge()
    cfg["bridge_ip"] = b.ip
    areas = b.entertainment_configurations()
    if not areas:
        sys.exit("No entertainment area found. Create one in the Hue app (Settings → Entertainment areas) and rerun.")
    for n, a in enumerate(areas):
        print(f"[{n}] {a['metadata']['name']}  ({len(a['channels'])} channels)")
    sel = 0 if len(areas) == 1 else int(input("Choose area: "))
    cfg["entertainment_id"] = areas[sel]["id"]
    save_config(cfg)
    print("Saved", CONFIG_FILE)


def cmd_areas():
    b = hue.load_bridge()
    for a in b.entertainment_configurations():
        print(a["metadata"]["name"], a["id"], a.get("status"))
        for ch in a["channels"]:
            print("  ch", ch["channel_id"], ch["position"], [m["service"]["rid"][:8] for m in ch["members"]])


def light_names(bridge, area):
    _, r = bridge.get("entertainment"); ents = {e["id"]: e for e in r.get("data", [])}
    _, d = bridge.get("device"); devs = {x["id"]: x for x in d.get("data", [])}
    out = {}
    for ch in area["channels"]:
        for m in ch["members"]:
            e = ents.get(m["service"]["rid"])
            if e and e["owner"]["rid"] in devs:
                out[ch["channel_id"]] = devs[e["owner"]["rid"]]["metadata"]["name"]
    return out


def cmd_run():
    import threading
    cfg = load_config()
    tv = philips_tv.load_tv()
    b = hue.load_bridge()
    area = next(a for a in b.entertainment_configurations() if a["id"] == cfg["entertainment_id"])
    s, topo = tv.get("ambilight/topology")
    names = light_names(b, area)

    def rebuild(cfg):
        zones = add_virtual_bottom(zone_positions(topo, cfg))
        return zones, build_mapping(channel_points(area["channels"], names, cfg), zones, cfg["spread"])

    zones, mapping = rebuild(cfg)
    print(f"Area '{area['metadata']['name']}': {len(mapping)} channels {names}, TV topology {topo}")

    # reader thread: always holds the newest TV colours (no waiting in the send loop)
    latest = {"cols": {}, "src": "?", "n": 0, "ms": 0.0}
    stop = {"flag": False}

    def reader():
        while not stop["flag"]:
            t0 = time.time()
            try:
                cols, src = read_colours(tv, cfg["source"])
                latest.update(cols=cols, src=src)
            except OSError:
                tv.conn = None
                time.sleep(0.5)
            latest["n"] += 1; latest["ms"] += (time.time() - t0) * 1000
            time.sleep(max(0, 0.02 - (time.time() - t0)))  # ≤ 50 reads/s

    stream = hue.EntertainmentStream(b, cfg["entertainment_id"])
    stream.start()
    signal.signal(signal.SIGINT, lambda *a: stop.update(flag=True))
    signal.signal(signal.SIGTERM, lambda *a: stop.update(flag=True))
    threading.Thread(target=reader, daemon=True).start()

    state = {cid: None for cid in mapping}
    frames, t_stat, t_prev = 0, time.time(), time.time()
    cfg_mtime = os.path.getmtime(CONFIG_FILE) if os.path.exists(CONFIG_FILE) else 0
    try:
        while not stop["flag"]:
            t0 = time.time()
            dt, t_prev = t0 - t_prev, t0
            # live config reload
            if os.path.exists(CONFIG_FILE) and os.path.getmtime(CONFIG_FILE) != cfg_mtime:
                cfg_mtime = os.path.getmtime(CONFIG_FILE)
                try:
                    cfg = load_config(); zones, mapping = rebuild(cfg); print("config reloaded", flush=True)
                except Exception as e:
                    print("config error:", e, flush=True)
            cols = fill_virtual(dict(latest["cols"]), zones, cfg["bottom_fill"])
            tau = cfg["smoothing_ms"] / 1000
            out = {}
            for cid, ws in mapping.items():
                tgt = [0.0, 0.0, 0.0]
                for w, key in ws:
                    c = cols.get(key, (0, 0, 0))
                    for i in range(3):
                        tgt[i] += w * c[i]
                p = state.get(cid) or tgt
                jump = max(abs(tgt[i] - p[i]) for i in range(3))
                t = tau / 4 if jump > cfg["scene_cut"] else tau
                k = 1 - math.exp(-dt / t) if t > 0 else 1
                n = tuple(p[i] + (tgt[i] - p[i]) * k for i in range(3))
                state[cid] = n
                out[cid] = adjust(n, cfg)
            stream.send(out)
            frames += 1
            if time.time() - t_stat >= 10:
                el = time.time() - t_stat
                rd = latest["n"] or 1
                print(f"{frames / el:5.1f} fps to Hue, {latest['n'] / el:5.1f} TV reads/s "
                      f"({latest['ms'] / rd:4.1f} ms), source={latest['src']}", flush=True)
                frames, t_stat = 0, time.time(); latest.update(n=0, ms=0.0)
            time.sleep(max(0, 1 / cfg["fps"] - (time.time() - t0)))
    finally:
        stop["flag"] = True
        stream.stop()
        print("stopped")


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else "run"
    {"setup": cmd_setup, "run": cmd_run, "areas": cmd_areas}.get(cmd, lambda: print(__doc__))()
