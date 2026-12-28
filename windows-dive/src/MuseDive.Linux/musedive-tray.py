#!/usr/bin/env python3
"""MuseDive Linux tray icon: StatusNotifierItem + dbusmenu (KDE Plasma).
Always visible. Green = armed, gray = stopped. Menu: toggle, status, quit.
Talks to the main app over its unix control socket."""
import json
import os
import socket
import struct
import sys

import dbus
import dbus.service
from dbus.mainloop.glib import DBusGMainLoop
from gi.repository import GLib

SOCK = os.path.join(os.environ.get("XDG_RUNTIME_DIR", "/tmp"), "musedive-linux.sock")
BUS_NAME = "org.kde.StatusNotifierItem-%d-1" % os.getpid()
OBJ = "/StatusNotifierItem"
MENU_OBJ = "/MenuBar"


def ctl(command):
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
            s.settimeout(3)
            s.connect(SOCK)
            s.sendall((command + "\n").encode())
            data = b""
            while not data.endswith(b"\n"):
                chunk = s.recv(4096)
                if not chunk:
                    break
                data += chunk
            return json.loads(data.decode("utf-8-sig") or "{}")
    except Exception:
        return None


def icon_pixmap(armed):
    size = 32
    r, g, b = (46, 204, 113) if armed else (140, 140, 140)
    pixels = bytearray()
    cx = cy = size / 2
    for y in range(size):
        for x in range(size):
            dx, dy = x - cx + 0.5, y - cy + 0.5
            dist = (dx * dx + dy * dy) ** 0.5
            if dist <= 13:
                a = 255
                # white inner dot (diver helmet window)
                if dist <= 5:
                    pixels += bytes([255, 255, 255, 255])
                else:
                    pixels += bytes([a, r, g, b])
            else:
                pixels += bytes([0, 0, 0, 0])
    return dbus.Array(
        [dbus.Struct((size, size, dbus.ByteArray(bytes(pixels))),
                     signature="iiay")],
        signature="(iiay)")


class Menu(dbus.service.Object):
    def __init__(self, bus, tray):
        super().__init__(bus, MENU_OBJ)
        self.tray = tray
        self.revision = 1

    def layout(self):
        st = self.tray.state
        armed = st.get("armed", False)
        status = st.get("status", "")
        items = [
            (1, {"label": "정지" if armed else "시작"}, []),
            (2, {"label": status or "상태 없음", "enabled": False}, []),
            (3, {"type": "separator"}, []),
            (4, {"label": "종료"}, []),
        ]
        children = []
        for item_id, props, kids in items:
            children.append(dbus.Struct(
                (item_id, dbus.Dictionary(props, signature="sv"),
                 dbus.Array(kids, signature="v")),
                signature="ia{sv}av"))
        return dbus.Struct(
            (0, dbus.Dictionary({}, signature="sv"),
             dbus.Array(children, signature="v")),
            signature="ia{sv}av")

    @dbus.service.method("com.canonical.dbusmenu", in_signature="iias",
                         out_signature="u(ia{sv}av)")
    def GetLayout(self, parent_id, recursion_depth, property_names):
        return (self.revision, self.layout())

    @dbus.service.method("com.canonical.dbusmenu", in_signature="aias",
                         out_signature="a(ia{sv})")
    def GetGroupProperties(self, ids, property_names):
        return []

    @dbus.service.method("com.canonical.dbusmenu", in_signature="is",
                         out_signature="v")
    def GetProperty(self, item_id, name):
        return dbus.String("")

    @dbus.service.method("com.canonical.dbusmenu", in_signature="isvu",
                         out_signature="")
    def Event(self, item_id, event_id, data, timestamp):
        if event_id != "clicked":
            return
        if item_id == 1:
            ctl("toggle")
            self.tray.refresh()
        elif item_id == 4:
            ctl("quit")
            GLib.timeout_add(500, lambda: sys.exit(0))

    @dbus.service.method("com.canonical.dbusmenu", in_signature="a(isvu)",
                         out_signature="ai")
    def EventGroup(self, events):
        for item_id, event_id, data, ts in events:
            self.Event(item_id, event_id, data, ts)
        return []

    @dbus.service.method("com.canonical.dbusmenu", in_signature="i",
                         out_signature="b")
    def AboutToShow(self, item_id):
        return False

    @dbus.service.method("com.canonical.dbusmenu", in_signature="ai",
                         out_signature="aiai")
    def AboutToShowGroup(self, ids):
        return ([], [])

    @dbus.service.signal("com.canonical.dbusmenu", signature="ui")
    def LayoutUpdated(self, revision, parent):
        pass

    def bump(self):
        self.revision += 1
        self.LayoutUpdated(self.revision, 0)


class Tray(dbus.service.Object):
    def __init__(self, bus):
        super().__init__(bus, OBJ)
        self.state = {}
        self.menu = Menu(bus, self)

    @dbus.service.method("org.freedesktop.DBus.Properties",
                         in_signature="ss", out_signature="v")
    def Get(self, interface, prop):
        return self.props().get(prop, dbus.String(""))

    @dbus.service.method("org.freedesktop.DBus.Properties",
                         in_signature="s", out_signature="a{sv}")
    def GetAll(self, interface):
        return self.props()

    def props(self):
        armed = self.state.get("armed", False)
        status = self.state.get("status", "")
        return {
            "Category": dbus.String("ApplicationStatus"),
            "Id": dbus.String("musedive-linux"),
            "Title": dbus.String("MuseDive Linux"),
            "Status": dbus.String("Active"),
            "IconName": dbus.String(""),
            "IconPixmap": icon_pixmap(armed),
            "OverlayIconName": dbus.String(""),
            "AttentionIconName": dbus.String(""),
            "ToolTip": dbus.Struct(
                ("", dbus.Array([], signature="(iiay)"),
                 "MuseDive Linux",
                 ("동작 중" if armed else "정지") + (": " + status if status else "")),
                signature="sa(iiay)ss"),
            "ItemIsMenu": dbus.Boolean(False),
            "Menu": dbus.ObjectPath(MENU_OBJ),
        }

    @dbus.service.method("org.kde.StatusNotifierItem", in_signature="ii",
                         out_signature="")
    def Activate(self, x, y):
        ctl("toggle")
        self.refresh()

    @dbus.service.method("org.kde.StatusNotifierItem", in_signature="ii",
                         out_signature="")
    def SecondaryActivate(self, x, y):
        pass

    @dbus.service.method("org.kde.StatusNotifierItem", in_signature="is",
                         out_signature="")
    def Scroll(self, delta, orientation):
        pass

    @dbus.service.signal("org.kde.StatusNotifierItem", signature="")
    def NewIcon(self):
        pass

    @dbus.service.signal("org.kde.StatusNotifierItem", signature="")
    def NewToolTip(self):
        pass

    def refresh(self):
        st = ctl("status")
        if st is None:
            # main app gone: tray goes too
            sys.exit(0)
        if st != self.state:
            self.state = st
            self.NewIcon()
            self.NewToolTip()
            self.menu.bump()
        return True


def main():
    DBusGMainLoop(set_as_default=True)
    bus = dbus.SessionBus()
    name = dbus.service.BusName(BUS_NAME, bus)
    tray = Tray(bus)
    tray.refresh()
    watcher = bus.get_object("org.kde.StatusNotifierWatcher",
                             "/StatusNotifierWatcher")
    watcher.RegisterStatusNotifierItem(
        BUS_NAME, dbus_interface="org.kde.StatusNotifierWatcher")
    GLib.timeout_add_seconds(2, tray.refresh)
    GLib.MainLoop().run()


if __name__ == "__main__":
    main()
