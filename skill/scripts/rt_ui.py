#!/usr/bin/env python3
"""RemoteTail UI automation primitives over RT01 shell.

Host-side only; parses uiautomator XML and drives input tap.
No on-device Python required.
"""

import html
import json
import os
import re
import socket
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from typing import Optional, Tuple, List, Dict, Any

# Reuse the RT01 framing from rt_shell.py
MAGIC = b"RT01"
FLAG_JSON, FLAG_BIN, FLAG_FIN = 1, 2, 4


def _send_frame(s, flags, payload=b""):
    if isinstance(payload, str):
        payload = payload.encode()
    s.sendall(MAGIC + struct.pack(">II", flags, len(payload)) + payload)


def _read_exact(s, n):
    buf = b""
    while len(buf) < n:
        chunk = s.recv(n - len(buf))
        if not chunk:
            raise EOFError("EOF after %d/%d bytes" % (len(buf), n))
        buf += chunk
    return buf


def _read_frame(s, timeout=120):
    s.settimeout(timeout)
    hdr = _read_exact(s, 12)
    flags, length = struct.unpack(">II", hdr[4:12])
    return flags, (_read_exact(s, length) if length else b"")


class RemoteTail:
    """Thin RT01 client: auth + shell commands."""

    def __init__(self, host: str, port: int, token: str,
                 connect_timeout: int = 15, auth_timeout: int = 60):
        self.host = host
        self.port = port
        self.token = token
        self.s = socket.create_connection((host, port), timeout=connect_timeout)
        _send_frame(self.s, FLAG_JSON, json.dumps({"token": token}))
        _, auth = _read_frame(self.s, auth_timeout)
        self.auth_reply = auth.decode("utf-8", "replace")
        if '"ok"' not in self.auth_reply:
            self.s.close()
            raise RuntimeError("auth failed: " + self.auth_reply)

    def shell(self, cmd: str, timeout: int = 240) -> Tuple[str, Optional[str]]:
        _send_frame(self.s, FLAG_JSON, json.dumps({"type": "shell", "command": cmd}))
        out = []
        while True:
            flags, payload = _read_frame(self.s, timeout)
            if flags & FLAG_JSON:
                txt = payload.decode("utf-8", "replace")
                if '"done"' in txt:
                    try:
                        return "".join(out), json.loads(txt).get("exit")
                    except Exception:
                        return "".join(out), None
            elif flags & FLAG_FIN:
                return "".join(out), None
            else:
                out.append(payload.decode("utf-8", "replace"))

    def close(self):
        try:
            _send_frame(self.s, FLAG_FIN, b"")
        except OSError:
            pass
        try:
            self.s.close()
        except OSError:
            pass

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()


try:
    from rt_bgcheck import ensure_screen_on
    _HAVE_BGCHECK = True
except Exception:  # keep rt_ui importable standalone
    _HAVE_BGCHECK = False


class RTUI:
    """UI automation layer over RemoteTail."""

    def __init__(self, rt: RemoteTail, display: Optional[Dict] = None):
        self.rt = rt
        self.display = display or {}
        self._xml_cache: Optional[ET.Element] = None
        self._xml_ts = 0

    # --- low-level ---

    def dump_ui(self, force: bool = False, timeout: int = 10) -> ET.Element:
        """Run uiautomator dump and parse XML. Caches for 2s unless forced."""
        if _HAVE_BGCHECK:
            ok, st = ensure_screen_on(self.rt)
            if not ok:
                raise RuntimeError(
                    "screen not ready (locked=%s); if a secure lock is set, stop and ask the user" % st.get("locked")
                )
        now = time.time()
        if not force and self._xml_cache is not None and now - self._xml_ts < 2:
            return self._xml_cache

        # uiautomator dump writes to /sdcard/ui.xml
        out, code = self.rt.shell(
            "uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml",
            timeout=timeout + 30
        )
        if code != "0" and code is not None:
            raise RuntimeError(f"uiautomator dump failed (exit={code}): {out[:200]}")

        # The RT01 shell transports the file bytes, then the RemoteTail handler
        # appends a newline. Lines arriving through the frame reader are
        # HTML-escaped (`<?xml ...`), so undo that before parsing.
        out = html.unescape(out.strip())

        # Strip any leading noise before the XML declaration
        xml_start = out.find("<?xml")
        if xml_start == -1:
            xml_start = out.find("<hierarchy")
        if xml_start > 0:
            out = out[xml_start:]

        self._xml_cache = ET.fromstring(out)
        self._xml_ts = now
        return self._xml_cache

    def _parse_bounds(self, bounds_str: str) -> Optional[Tuple[int, int, int, int]]:
        """Parse bounds='[x1,y1][x2,y2]' into (x1,y1,x2,y2)."""
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds_str)
        if m:
            return tuple(map(int, m.groups()))
        return None

    # --- queries ---

    def find(self,
             text_re: Optional[str] = None,
             rid_re: Optional[str] = None,
             class_re: Optional[str] = None,
             clickable: Optional[bool] = None,
             checkable: Optional[bool] = None,
             enabled: Optional[bool] = None,
             focused: Optional[bool] = None,
             root: Optional[ET.Element] = None,
             max_results: int = 200) -> List[Dict[str, Any]]:
        """
        Find nodes matching criteria. Returns list of dicts with:
        {bounds, text, resource_id, class, package, checkable, checked, clickable, enabled, focused, ...}

        max_results defaults to 200 (all) — an agent enumerating rows must see
        the whole list, not just the first hit. Use max_results=1 for the
        find_first() shape.
        """
        root = root or self.dump_ui()
        results = []
        for node in root.iter("node"):
            if clickable is not None and node.attrib.get("clickable") != ("true" if clickable else "false"):
                continue
            if checkable is not None and node.attrib.get("checkable") != ("true" if checkable else "false"):
                continue
            if enabled is not None and node.attrib.get("enabled") != ("true" if enabled else "false"):
                continue
            if focused is not None and node.attrib.get("focused") != ("true" if focused else "false"):
                continue
            if text_re and not re.search(text_re, node.attrib.get("text", "")):
                continue
            if rid_re and not re.search(rid_re, node.attrib.get("resource-id", "")):
                continue
            if class_re and not re.search(class_re, node.attrib.get("class", "")):
                continue

            bounds = self._parse_bounds(node.attrib.get("bounds", ""))
            results.append({
                "bounds": bounds,
                "text": node.attrib.get("text", ""),
                "resource_id": node.attrib.get("resource-id", ""),
                "class": node.attrib.get("class", ""),
                "package": node.attrib.get("package", ""),
                "checkable": node.attrib.get("checkable") == "true",
                "checked": node.attrib.get("checked") == "true",
                "clickable": node.attrib.get("clickable") == "true",
                "enabled": node.attrib.get("enabled") == "true",
                "focused": node.attrib.get("focused") == "true",
                "content_desc": node.attrib.get("content-desc", ""),
            })
            if len(results) >= max_results:
                break
        return results

    def find_first(self, **kwargs) -> Optional[Dict[str, Any]]:
        res = self.find(max_results=1, **kwargs)
        return res[0] if res else None

    def wait_for(self,
                 text_re: Optional[str] = None,
                 rid_re: Optional[str] = None,
                 class_re: Optional[str] = None,
                 timeout: float = 10.0,
                 interval: float = 0.5,
                 clickable: Optional[bool] = True) -> Optional[Dict[str, Any]]:
        """Poll until a matching node appears or timeout."""
        deadline = time.time() + timeout
        while time.time() < deadline:
            node = self.find_first(text_re=text_re, rid_re=rid_re, class_re=class_re, clickable=clickable)
            if node:
                return node
            time.sleep(interval)
            self.dump_ui(force=True)
        return None

    # --- actions ---

    def tap_bounds(self, bounds: Tuple[int, int, int, int],
                   post_delay: float = 0.3) -> Tuple[str, Optional[str]]:
        """Tap the center of bounds (physical pixels)."""
        x = (bounds[0] + bounds[2]) // 2
        y = (bounds[1] + bounds[3]) // 2
        out, code = self.rt.shell(f"input tap {x} {y}")
        if post_delay:
            time.sleep(post_delay)
        return out, code

    def tap(self,
            text_re: Optional[str] = None,
            rid_re: Optional[str] = None,
            class_re: Optional[str] = None,
            post_delay: float = 0.3,
            verify: bool = True) -> bool:
        """Find first matching clickable node and tap it."""
        if _HAVE_BGCHECK:
            ok, st = ensure_screen_on(self.rt)
            if not ok:
                raise RuntimeError(
                    "screen not ready (locked=%s); if a secure lock is set, stop and ask the user" % st.get("locked")
                )
        node = self.find_first(text_re=text_re, rid_re=rid_re, class_re=class_re, clickable=True)
        if not node or not node["bounds"]:
            return False
        self.tap_bounds(node["bounds"], post_delay=post_delay)
        if verify:
            # Re-dump and check focus changed or something else happened
            self.dump_ui(force=True)
        return True

    def swipe(self, x1: int, y1: int, x2: int, y2: int, duration: int = 300):
        out, code = self.rt.shell(f"input swipe {x1} {y1} {x2} {y2} {duration}")
        time.sleep(duration / 1000.0 + 0.2)
        return out, code

    def back(self):
        out, code = self.rt.shell("input keyevent KEYCODE_BACK")
        time.sleep(0.3)
        return out, code

    def home(self):
        out, code = self.rt.shell("input keyevent KEYCODE_HOME")
        time.sleep(0.3)
        return out, code

    # --- high-level flows ---

    def get_focused_app(self) -> Optional[str]:
        """Return package/activity of current foreground app."""
        out, _ = self.rt.shell("dumpsys activity activities 2>/dev/null | grep -E 'mResumedActivity|ResumedActivity' | head -1")
        m = re.search(r"ActivityRecord\{[^}]*u0\s+([^/\s]+)/", out)
        return m.group(1) if m else None

    def get_display_metrics(self) -> Dict[str, int]:
        """Return {width, height, density} from wm size/density."""
        out, _ = self.rt.shell("wm size; wm density")
        metrics = {}
        for line in out.splitlines():
            if "Physical size" in line:
                m = re.search(r"(\d+)x(\d+)", line)
                if m:
                    metrics["width"] = int(m.group(1))
                    metrics["height"] = int(m.group(2))
            elif "Override density" in line or "Density" in line:
                m = re.search(r"(\d+)", line)
                if m:
                    metrics["density"] = int(m.group(1))
        self.display.update(metrics)
        return self.display

    def open_app_details(self, package: str):
        """Open the App Info screen for a package."""
        self.rt.shell(f"am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:{package} >/dev/null 2>&1")
        time.sleep(1.5)
        self.dump_ui(force=True)

    def open_permissions(self, package: str):
        """Open app details, then tap 'Permissions' row.

        Match on ALL nodes, not just clickable ones: on Pixel/Android 17 the
        Permissions row is a `android.widget.TextView` with clickable="false"
        (verified) so a clickable-only wait_for never finds it. Tap the text
        bounds directly - the parent row handles the click.
        """
        self.open_app_details(package)
        node = self.wait_for(text_re=r"^Permissions$", timeout=5, clickable=None)
        if node and node["bounds"]:
            self.tap_bounds(node["bounds"])
            time.sleep(1)
            self.dump_ui(force=True)
            return True
        return False

    def grant_permission(self, package: str, permission_label: str,
                         allow_while_using: bool = False,
                         allow_all_time: bool = False) -> bool:
        """
        Grant a permission by label (e.g. "Notifications", "Camera", "Location").
        - allow_while_using: tap "Allow only while using the app" if present
        - allow_all_time: tap "Allow all the time" (location) or "Allow" (notifications)
        """
        if not self.open_permissions(package):
            return False

        # Find the permission row (also match non-clickable text nodes)
        node = self.wait_for(text_re=re.escape(permission_label), timeout=5, clickable=None)
        if not node or not node["bounds"]:
            return False

        self.tap_bounds(node["bounds"])
        time.sleep(1)
        self.dump_ui(force=True)

        # Now on the permission detail screen; tap the appropriate Allow button
        if allow_all_time:
            # Location: "Allow all the time" / Notifications: "Allow"
            node = self.wait_for(text_re=r"Allow all the time|^Allow$", timeout=3)
        elif allow_while_using:
            node = self.wait_for(text_re=r"Allow only while using", timeout=3)
        else:
            # Default: first clickable "Allow" button
            node = self.wait_for(text_re=r"^Allow$", timeout=3)

        if node and node["bounds"]:
            self.tap_bounds(node["bounds"])
            time.sleep(0.5)
            self.dump_ui(force=True)
            return True
        return False

    def list_permissions(self, package: str) -> List[Dict]:
        """Return declared/requested permissions from dumpsys package."""
        out, _ = self.rt.shell(f"dumpsys package {package} 2>/dev/null | grep -A 50 'requested permissions:'")
        perms = []
        for line in out.splitlines():
            m = re.search(r"android\.permission\.([A-Z_]+)", line)
            if m:
                perms.append({"name": m.group(1), "full": m.group(0)})
        return perms


def main():
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("host")
    ap.add_argument("port", type=int)
    ap.add_argument("--token", default=os.environ.get("REMOTETAIL_TOKEN", ""))
    ap.add_argument("--dump", action="store_true")
    ap.add_argument("--find", help="text regex to find")
    ap.add_argument("--label", help="text regex to find among ALL nodes (incl. non-clickable rows)")
    ap.add_argument("--tap", help="text regex to find and tap")
    args = ap.parse_args()

    if not args.token:
        sys.stderr.write("Token required (--token or REMOTETAIL_TOKEN)\n")
        sys.exit(2)

    rt = RemoteTail(args.host, args.port, args.token)
    try:
        ui = RTUI(rt)
        if args.dump:
            root = ui.dump_ui(force=True)
            ET.dump(root)
        elif args.find:
            for n in ui.find(text_re=args.find, clickable=True):
                print(n)
        elif args.label:
            # Row text is often on a NON-clickable child of the clickable row;
            # drop the clickable filter so a row shows even without a target.
            for n in ui.find(text_re=args.label):
                print(n)
        elif args.tap:
            ok = ui.tap(text_re=args.tap)
            print("tap ok" if ok else "tap failed")
    finally:
        rt.close()


if __name__ == "__main__":
    main()