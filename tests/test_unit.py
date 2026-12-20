"""Unit tests: fast-mode server access control and cable detection.

    python3 -m unittest discover -s tests
"""

import os
import shutil
import socket
import struct
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from directshare import config, links, sharing  # noqa: E402

SFTP_INIT = struct.pack(">IBI", 5, 1, 3)  # length, SSH_FXP_INIT, version 3


def sftp_handshake(port: int, token: str | None) -> bool:
    """True if an SFTP server answers on the port after sending the token."""
    with socket.socket(socket.AF_INET6, socket.SOCK_STREAM) as s:
        s.settimeout(5)
        s.connect(("::1", port, 0, 0))
        try:
            if token is not None:
                s.sendall(token.encode() + b"\n")
            s.sendall(SFTP_INIT)
            head = s.recv(5, socket.MSG_WAITALL)
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            return False  # the server hung up on us: rejected
        return len(head) == 5 and head[4] == 2  # SSH_FXP_VERSION


@unittest.skipUnless(sharing.sftp_server(), "sftp-server not installed")
class DirectServerTest(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())

    def tearDown(self):
        shutil.rmtree(self.dir, ignore_errors=True)

    def start(self, peer_address: str) -> sharing.DirectFileServer:
        server = sharing.DirectFileServer(self.dir)
        server.start("::1", 0, peer_address)
        self.addCleanup(server.stop)
        return server

    def test_right_token_gets_sftp(self):
        server = self.start("::1")
        self.assertTrue(sftp_handshake(server.port, server.token))

    def test_wrong_token_is_rejected(self):
        server = self.start("::1")
        self.assertFalse(sftp_handshake(server.port, "0" * 64))

    def test_missing_token_is_rejected(self):
        server = self.start("::1")
        self.assertFalse(sftp_handshake(server.port, None))

    def test_other_address_is_rejected(self):
        server = self.start("fe80::1")  # only the peer may connect; we come from ::1
        self.assertFalse(sftp_handshake(server.port, server.token))

    def test_token_split_across_segments(self):
        server = self.start("::1")
        with socket.socket(socket.AF_INET6, socket.SOCK_STREAM) as s:
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            s.settimeout(5)
            s.connect(("::1", server.port, 0, 0))
            data = server.token.encode() + b"\n"
            s.sendall(data[:10])
            time.sleep(0.2)
            s.sendall(data[10:] + SFTP_INIT)
            head = s.recv(5, socket.MSG_WAITALL)
        self.assertEqual(head[4:5], b"\x02")

    def test_tokens_are_unique_per_session(self):
        self.assertNotEqual(self.start("::1").token, self.start("::1").token)


class LinkDetectionTest(unittest.TestCase):
    """Fake /sys trees for the providers."""

    def setUp(self):
        self.root = Path(tempfile.mkdtemp())
        self.net = self.root / "class/net"
        self.tb = self.root / "bus/thunderbolt/devices"
        self.net.mkdir(parents=True)
        self.addCleanup(shutil.rmtree, self.root, True)

    def add_iface(self, name, driver="e1000e", wireless=False, physical=True, iftype="1"):
        dev = self.net / name
        dev.mkdir()
        (dev / "type").write_text(iftype + "\n")
        if physical:
            hw = self.root / "devices" / name
            (hw / "driver").parent.mkdir(parents=True, exist_ok=True)
            drv = self.root / "drivers" / driver
            drv.mkdir(parents=True, exist_ok=True)
            os.symlink(drv, hw / "driver")
            os.symlink(hw, dev / "device")
        if wireless:
            (dev / "wireless").mkdir()

    def test_ethernet_excludes_wifi_virtual_and_thunderbolt(self):
        self.add_iface("enp3s0")
        self.add_iface("enx001122", driver="r8152")  # USB Ethernet adapter counts as Ethernet
        self.add_iface("wlp2s0", driver="iwlwifi", wireless=True)
        self.add_iface("veth0", physical=False)
        self.add_iface("thunderbolt0", driver="thunderbolt-net")
        self.add_iface("tbt-renamed", driver="thunderbolt-net")
        self.assertEqual(links.EthernetLinkProvider(self.net).candidates(), ["enp3s0", "enx001122"])

    def test_usb_bridge_cable(self):
        self.add_iface("enp3s0")
        self.add_iface("usb0", driver="plusb")
        self.add_iface("enx001122", driver="r8152")
        self.assertEqual(links.UsbBridgeLinkProvider(self.net).candidates(), ["usb0"])
        self.assertNotIn("usb0", links.EthernetLinkProvider(self.net).candidates())

    def test_phone_tethering_is_labelled(self):
        self.add_iface("enx0a1b2c", driver="rndis_host")
        provider = links.EthernetLinkProvider(self.net)
        self.assertEqual(provider.candidates(), ["enx0a1b2c"])
        kind = "usb-phone" if links._driver(self.net / "enx0a1b2c") in links.PHONE_TETHER_DRIVERS else "ethernet"
        self.assertEqual(kind, "usb-phone")
        self.assertEqual(links.Link("enx0a1b2c", 3, "usb-phone", True, None).label, "USB (phone)")

    def test_usbc_finds_thunderbolt_net_by_driver(self):
        self.add_iface("enp3s0")
        self.add_iface("thunderbolt0", driver="thunderbolt-net")
        self.add_iface("tbt-renamed", driver="thunderbolt-net")
        provider = links.UsbCLinkProvider(self.net, self.tb)
        self.assertEqual(provider.candidates(), ["tbt-renamed", "thunderbolt0"])

    def test_usbc_placeholder_only_with_controller(self):
        provider = links.UsbCLinkProvider(self.net, self.tb)
        self.assertEqual(provider.links(), [])  # no USB4/Thunderbolt controller
        (self.tb / "domain0").mkdir(parents=True)
        placeholder = provider.links()
        self.assertEqual(len(placeholder), 1)
        self.assertEqual(placeholder[0].kind, "usb-c")
        self.assertFalse(placeholder[0].carrier)
        self.assertTrue(placeholder[0].note)

    def test_host_to_host_usb_error_is_recognised(self):
        log = "usb usb4-port2: config error\nusb usb4-port2: Cannot enable. Maybe the USB cable is bad?\n"
        self.assertTrue(links.is_host_to_host_error(log))
        self.assertFalse(links.is_host_to_host_error("usb 1-4: new high-speed USB device number 5 using xhci_hcd\n"))
        self.assertFalse(links.is_host_to_host_error("thunderbolt 0-3: new host found, vendor=0x1d6b device=0x4\n"))

    def test_override_kinds(self):
        provider = links.OverrideLinkProvider("veth0, veth1:usb-c")
        self.assertEqual(provider.kinds, {"veth0": "ethernet", "veth1": "usb-c"})


class MountLocationTest(unittest.TestCase):
    """The mounts must stay out of the shared home folder (no recursion)."""

    def setUp(self):
        self.root = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root, True)
        self.home = self.root / "home"
        self.runtime = self.root / "run"
        self.home.mkdir()
        self.runtime.mkdir()
        patcher = mock.patch.dict(os.environ, {
            "HOME": str(self.home), "XDG_RUNTIME_DIR": str(self.runtime),
        })
        patcher.start()
        self.addCleanup(patcher.stop)
        os.environ.pop("DIRECTSHARE_HOME", None)

    def test_mounts_are_outside_the_home_folder(self):
        base = config.mount_base()
        self.assertTrue(base.is_relative_to(self.runtime))
        self.assertFalse(base.is_relative_to(self.home))
        self.assertEqual(config.mount_links_dir(), self.home / config.APP_NAME)

    def test_override_keeps_state_together(self):
        with mock.patch.dict(os.environ,
                             {"DIRECTSHARE_HOME": str(self.root / "ds")}):
            self.assertEqual(config.mount_base(), self.root / "ds/mnt")
            self.assertEqual(config.mount_links_dir(), self.root / "ds/links")


class PeerMountLinkTest(unittest.TestCase):
    """~/DirectShare/<peer> is only a symlink to the real mount."""

    def setUp(self):
        self.root = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root, True)
        patcher = mock.patch.dict(os.environ,
                                  {"DIRECTSHARE_HOME": str(self.root / "ds")})
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_pick_mountpoint_uses_private_base_and_link_name(self):
        mountpoint, link = sharing.PeerMount._pick_mountpoint("laptop")
        self.assertEqual(mountpoint, self.root / "ds/mnt/laptop")
        self.assertEqual(link, self.root / "ds/links/laptop")
        self.assertEqual(mountpoint.parent.stat().st_mode & 0o777, 0o700)
        # a name in use is skipped for the mount point and its link
        mountpoint.mkdir(parents=True)
        (mountpoint / "keep").write_text("x")
        mountpoint2, link2 = sharing.PeerMount._pick_mountpoint("laptop")
        self.assertEqual(mountpoint2, self.root / "ds/mnt/laptop-2")
        self.assertEqual(link2, self.root / "ds/links/laptop-2")

    def test_link_is_created_and_removed(self):
        mount = sharing.PeerMount(self.root / "session", "laptop")
        mount._expose()
        self.assertTrue(mount.link.is_symlink())
        self.assertEqual(os.readlink(mount.link), str(mount.mountpoint))
        mount._unexpose()
        self.assertFalse(mount.link.is_symlink())
        self.assertFalse(mount.link.parent.exists())

    def test_existing_real_folder_is_not_replaced(self):
        mount = sharing.PeerMount(self.root / "session", "laptop")
        mount.link.mkdir(parents=True)
        (mount.link / "mine.txt").write_text("keep")
        mount._expose()
        self.assertFalse(mount.link.is_symlink())
        self.assertEqual(mount.link, mount.mountpoint)
        self.assertEqual((self.root / "ds/links/laptop/mine.txt").read_text(),
                         "keep")

    def test_cleanup_removes_stale_links_and_keeps_other_files(self):
        links_dir = config.mount_links_dir()
        links_dir.mkdir(parents=True)
        os.symlink(config.mount_base() / "laptop", links_dir / "laptop")
        (links_dir / "notes.txt").write_text("mine")
        legacy = links_dir / "desktop"  # old versions mounted right here
        legacy.mkdir()
        sharing.cleanup_stale_mounts()
        self.assertFalse((links_dir / "laptop").is_symlink())
        self.assertTrue((links_dir / "notes.txt").exists())
        self.assertFalse(legacy.exists())
        self.assertTrue(links_dir.is_dir())


if __name__ == "__main__":
    unittest.main()
