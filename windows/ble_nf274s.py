"""
NOYAFA NF-274S / NF-273L Bluetooth LE Driver for Windows (WinRT).
Hardware-verified live against NF27-XHXXKB (76:C1:31:50:24:B8).

Protocol:
  Service UUID: 0000fff0-0000-1000-8000-00805f9b34fb
  Write   UUID: 0000fff6-0000-1000-8000-00805f9b34fb
  Notify  UUID: 0000fff7-0000-1000-8000-00805f9b34fb

TX Frame (6 bytes): [0xAA, 0x55, CMD, FLAG, 0x0D, BCC] (BCC = XOR of bytes 0..4)
  0x80 0x01 : Power OFF
  0x81 0x01 : Aiming Laser ON  (takes ~250ms, keeps laser ON continuously)
  0x81 0x00 : Laser OFF        (also drains FIFO after any in-flight 0x83!)
  0x82 0x00 : Query State      (returns S1, S0; S0&0x40=Rear, S0&0x08=LaserON; does NOT kill laser)
  0x83 0x00 : Single Measure   (auto-fires laser, returns 1 DISTANCE frame in ~450-650ms, auto-turns laser OFF!)

RX Frame (13 bytes): [0xCC, 0x33, CMD, FLAG, STATUS, D3, D2, D1, D0, S1, S0, 0x0D, BCC]
  STATUS == 0x59 ('Y') and CMD == 0x83 and FLAG == 0x00 => uint32 BE bytes 5..8 = distance in mm.
"""
import asyncio
import struct
import threading
import time
import uuid
from typing import Callable, List, Optional, Tuple

from winrt.windows.devices.bluetooth import BluetoothLEDevice, BluetoothCacheMode
from winrt.windows.devices.bluetooth.genericattributeprofile import (
    GattClientCharacteristicConfigurationDescriptorValue,
    GattWriteOption,
)
from winrt.windows.devices.enumeration import DeviceInformation
from winrt.windows.storage.streams import DataReader, DataWriter

SVC_UUID = uuid.UUID("0000fff0-0000-1000-8000-00805f9b34fb")
WRITE_UUID = uuid.UUID("0000fff6-0000-1000-8000-00805f9b34fb")
NOTIFY_UUID = uuid.UUID("0000fff7-0000-1000-8000-00805f9b34fb")


def build_cmd(cmd: int, flag: int = 0x00) -> bytes:
    frame = [0xAA, 0x55, cmd, flag, 0x0D]
    bcc = 0
    for b in frame:
        bcc ^= b
    frame.append(bcc)
    return bytes(frame)


CMD_POWER_OFF = build_cmd(0x80, 0x01)  # AA 55 80 01 0D 73
CMD_LASER_ON = build_cmd(0x81, 0x01)   # AA 55 81 01 0D 72
CMD_LASER_OFF = build_cmd(0x81, 0x00)  # AA 55 81 00 0D 73
CMD_STATE = build_cmd(0x82, 0x00)      # AA 55 82 00 0D 70
CMD_MEASURE = build_cmd(0x83, 0x00)    # AA 55 83 00 0D 71


def mac_to_int(mac: str) -> int:
    return int(mac.replace(":", "").replace("-", "").strip(), 16)


def int_to_mac(val: int) -> str:
    h = f"{val:012X}"
    return ":".join(h[i:i + 2] for i in range(0, 12, 2))


def parse_nf274s_frame(data: bytes) -> Tuple[Optional[int], str, Optional[str], Optional[Tuple[int, int]], int]:
    """
    Returns (distance_mm_or_None, tag, error_msg_or_None, (s1, s0)_or_None, cmd_byte).
    Note: Only CMD 0x82 (STATE) carries valid (S1, S0) hardware flags:
      S0 bit 6 (0x40): 1 = Rear (ĐUÔI THƯỚC), 0 = Front (ĐẦU THƯỚC)
      S0 bit 3 (0x08): 1 = Laser ON, 0 = Laser OFF
    """
    if len(data) < 13 or data[0] != 0xCC or data[1] != 0x33:
        return None, "UNKNOWN", None, None, -1
    bcc = 0
    for b in data[:12]:
        bcc ^= b
    if bcc != data[12]:
        return None, "BAD_CHECKSUM", "Sai checksum XOR", None, -1
    cmd, flag, status = data[2], data[3], data[4]
    st_bytes = (data[9], data[10]) if cmd == 0x82 else None
    if cmd == 0x83 and flag == 0x00:
        if status == 0x59:  # 'Y'
            mm = struct.unpack(">I", data[5:9])[0]
            return mm, "DISTANCE", None, None, cmd
        elif status == 0x4E:  # 'N'
            return None, "INVALID_READING", "Thước báo lỗi đo ('N') — hướng tia laser tới mục tiêu > 5cm", None, cmd
    if cmd == 0x81:
        return None, "LASER_ACK", None, None, cmd
    if cmd == 0x82:
        return None, "STATE", None, st_bytes, cmd
    return None, "ACK", None, st_bytes, cmd


class NF274SBleManager:
    """
    Clean serialized WinRT BLE controller for NOYAFA NF-274S.

    Measurement modes:
      - "idle": ready; accepts physical MEAS button presses on the meter (1 reading per press).
      - "single_shot": 1 tap -> sends strictly 1 CMD_MEASURE (83 00) -> receives strictly 1 DISTANCE ->
                       meter automatically turns laser OFF -> returns to "idle".
      - "continuous": serial 1-in-flight CMD_MEASURE stream (0ms gap after each RX, ~2.2 Hz) ->
                      ONLY fires on_live_distance() for real-time display (NEVER auto-commits!).
      - "stopping": drains any mid-flight 0x83 packet until CMD_LASER_OFF (81 00) ACK returns ->
                    guarantees ZERO phantom trailing measurements!
    """

    def __init__(
        self,
        on_distance: Callable[[int, str], None],
        on_status: Callable[[bool, str, str], None],
        on_log: Optional[Callable[[str], None]] = None,
        on_state: Optional[Callable[[int, int], None]] = None,
        on_live_distance: Optional[Callable[[int, str], None]] = None,
    ):
        self.on_distance = on_distance
        self.on_status = on_status
        self.on_log = on_log
        self.on_state = on_state
        self.on_live_distance = on_live_distance

        self.last_s1: Optional[int] = None
        self.last_s0: Optional[int] = None
        self.measure_mode = "idle"  # "idle" | "single_shot" | "continuous" | "stopping"
        self.laser_on = False

        self._loop: Optional[asyncio.AbstractEventLoop] = None
        self._thread: Optional[threading.Thread] = None
        self._stop_event = threading.Event()

        # Serialized measurement control primitives (initialized on asyncio loop)
        self._op_lock: Optional[asyncio.Lock] = None
        self._ev_83: Optional[asyncio.Event] = None
        self._ev_81: Optional[asyncio.Event] = None
        self._ev_82: Optional[asyncio.Event] = None
        self._rx_83_result: Optional[Tuple[str, int, str]] = None
        self._cont_task: Optional[asyncio.Task] = None

        self._dev = None
        self._svc = None
        self._write_ch = None
        self._notify_ch = None
        self._notify_token = None
        self._conn_token = None

        self.connected = False
        self.device_name = ""
        self.target_mac: Optional[str] = None
        self._last_tx_time = 0.0
        self._last_phys_sig = (0, 0.0)
        self._auto_reconnect = True

    def _log(self, msg: str):
        if self.on_log:
            try:
                self.on_log(msg)
            except Exception:
                pass

    def start(self, initial_mac: Optional[str] = None):
        self.target_mac = initial_mac
        if self._thread and self._thread.is_alive():
            return
        self._stop_event.clear()
        self._thread = threading.Thread(target=self._run_loop, daemon=True)
        self._thread.start()

    def stop(self):
        self._auto_reconnect = False
        self._stop_event.set()
        if self._loop and self._loop.is_running():
            asyncio.run_coroutine_threadsafe(self._disconnect_async(), self._loop)
            self._loop.call_soon_threadsafe(self._loop.stop)

    def _run_loop(self):
        self._loop = asyncio.new_event_loop()
        asyncio.set_event_loop(self._loop)
        self._op_lock = asyncio.Lock()
        self._ev_83 = asyncio.Event()
        self._ev_81 = asyncio.Event()
        self._ev_82 = asyncio.Event()
        self._loop.create_task(self._maintenance_loop())
        try:
            self._loop.run_forever()
        finally:
            try:
                self._loop.run_until_complete(self._disconnect_async())
            except Exception:
                pass
            self._loop.close()

    async def _maintenance_loop(self):
        await asyncio.sleep(0.3)
        if not self.target_mac:
            found = await self._discover_devices_async(scan_seconds=3.0)
            if found:
                self.target_mac = found[0][0]
        if self.target_mac:
            await self._connect_async(self.target_mac)

        while not self._stop_event.is_set():
            await asyncio.sleep(0.8)
            if self._stop_event.is_set():
                break
            now = time.time()
            if self.connected and self._write_ch:
                # ONLY poll CMD_STATE (0x82) while completely idle so we never collide with measurement commands
                if (
                    self.measure_mode == "idle"
                    and self._op_lock is not None
                    and not self._op_lock.locked()
                    and (now - self._last_tx_time) >= 2.5
                ):
                    try:
                        await self._write_raw_async(CMD_STATE, "STATE_POLL", quiet=True)
                    except Exception:
                        self._log("Mất kết nối khi đồng bộ trạng thái, đang thử nối lại...")
                        await self._disconnect_async()
            elif self._auto_reconnect and self.target_mac:
                try:
                    await self._connect_async(self.target_mac, silent=True)
                except Exception:
                    pass

    def scan_devices(self, callback: Callable[[List[Tuple[str, str]]], None], scan_seconds: float = 4.0):
        if not self._loop:
            return
        async def _job():
            res = await self._discover_devices_async(scan_seconds=scan_seconds)
            callback(res)
        asyncio.run_coroutine_threadsafe(_job(), self._loop)

    async def _discover_devices_async(self, scan_seconds: float = 4.0) -> List[Tuple[str, str]]:
        """Finds both Windows-paired/known NF27-* devices AND actively advertising BLE NF27-* devices."""
        results = {}
        try:
            aqs = BluetoothLEDevice.get_device_selector()
            infos = await DeviceInformation.find_all_async(aqs)
            for info in infos:
                name = info.name or ""
                if "NF27" in name.upper():
                    try:
                        dev = await BluetoothLEDevice.from_id_async(info.id)
                        if dev:
                            mac = int_to_mac(dev.bluetooth_address)
                            results[mac] = name
                            dev.close()
                    except Exception:
                        pass
        except Exception as e:
            self._log(f"Lỗi quét thiết bị đã ghép nối: {e}")

        try:
            from bleak import BleakScanner
            found = await BleakScanner.discover(timeout=scan_seconds)
            for d in found:
                nm = d.name or ""
                if nm.upper().startswith("NF27-") or "NF27" in nm.upper():
                    results[d.address.upper()] = nm
        except Exception as e:
            self._log(f"Ghi chú quét BLE: {e}")

        return list(results.items())

    def connect(self, mac: str):
        self.target_mac = mac.upper()
        self._auto_reconnect = True
        if self._loop:
            asyncio.run_coroutine_threadsafe(self._connect_async(self.target_mac), self._loop)

    def disconnect(self):
        self._auto_reconnect = False
        if self._loop:
            asyncio.run_coroutine_threadsafe(self._disconnect_async(), self._loop)

    async def _connect_async(self, mac: str, silent: bool = False):
        await self._disconnect_async(emit=False)
        if not silent:
            self.on_status(False, mac, f"Đang kết nối {mac}...")
        try:
            dev = await BluetoothLEDevice.from_bluetooth_address_async(mac_to_int(mac))
            if not dev:
                if not silent:
                    self.on_status(False, "", f"Không tìm thấy thiết bị {mac}")
                return

            svcs = await dev.get_gatt_services_for_uuid_async(SVC_UUID, BluetoothCacheMode.UNCACHED)
            if svcs.status != 0 or len(svcs.services) == 0:
                dev.close()
                if not silent:
                    self.on_status(False, "", "Thước chưa bật Bluetooth hoặc đang ngủ (hãy bấm nút trên thước)")
                return

            svc = svcs.services[0]
            chars_res = await svc.get_characteristics_async(BluetoothCacheMode.UNCACHED)
            if chars_res.status != 0:
                svc.close()
                dev.close()
                if not silent:
                    self.on_status(False, "", "Không đọc được đặc tính GATT")
                return

            write_ch = None
            notify_ch = None
            for ch in chars_res.characteristics:
                if ch.uuid == WRITE_UUID:
                    write_ch = ch
                elif ch.uuid == NOTIFY_UUID:
                    notify_ch = ch

            if not write_ch or not notify_ch:
                svc.close()
                dev.close()
                if not silent:
                    self.on_status(False, "", "Không thấy kênh FFF6/FFF7 của thước NF-274S")
                return

            self._dev = dev
            self._svc = svc
            self._write_ch = write_ch
            self._notify_ch = notify_ch

            self._notify_token = notify_ch.add_value_changed(self._on_value_changed)
            cccd_status = await notify_ch.write_client_characteristic_configuration_descriptor_async(
                GattClientCharacteristicConfigurationDescriptorValue.NOTIFY
            )
            if cccd_status != 0:
                await self._disconnect_async(emit=False)
                if not silent:
                    self.on_status(False, "", f"Lỗi bật Notify (code={cccd_status})")
                return

            self._conn_token = dev.add_connection_status_changed(self._on_conn_status_changed)
            self.connected = True
            self.measure_mode = "idle"
            self.laser_on = False
            self.device_name = dev.name or mac
            self._last_tx_time = time.time()
            self.on_status(True, self.device_name, f"Đã kết nối {self.device_name} ({mac})")
            self._log(f"Kết nối thành công {self.device_name} ({mac})")
            try:
                await asyncio.sleep(0.15)
                await self._write_raw_async(CMD_STATE, "INIT_STATE")
            except Exception:
                pass
        except Exception as e:
            await self._disconnect_async(emit=False)
            if not silent:
                self.on_status(False, "", f"Lỗi kết nối BLE: {e}")

    async def _disconnect_async(self, emit: bool = True):
        was_connected = self.connected
        self.connected = False
        self.measure_mode = "idle"
        self.laser_on = False
        if self._cont_task is not None:
            try:
                self._cont_task.cancel()
            except Exception:
                pass
            self._cont_task = None
        try:
            if self._notify_ch and self._notify_token is not None:
                try:
                    await self._notify_ch.write_client_characteristic_configuration_descriptor_async(
                        GattClientCharacteristicConfigurationDescriptorValue.NONE
                    )
                except Exception:
                    pass
                try:
                    self._notify_ch.remove_value_changed(self._notify_token)
                except Exception:
                    pass
        except Exception:
            pass
        try:
            if self._dev and self._conn_token is not None:
                self._dev.remove_connection_status_changed(self._conn_token)
        except Exception:
            pass
        for obj in (self._svc, self._dev):
            try:
                if obj:
                    obj.close()
            except Exception:
                pass
        self._dev = None
        self._svc = None
        self._write_ch = None
        self._notify_ch = None
        self._notify_token = None
        self._conn_token = None
        if emit and was_connected:
            self.on_status(False, "", "Đã ngắt kết nối thước")

    def _on_conn_status_changed(self, sender, args):
        try:
            if int(sender.connection_status) == 0 and self.connected:
                self.connected = False
                self.measure_mode = "idle"
                self.laser_on = False
                self.on_status(False, "", "Thước vừa ngắt kết nối (đang chờ nối lại...)")
        except Exception:
            pass

    def _signal_event(self, ev: Optional[asyncio.Event]):
        if self._loop and ev is not None:
            self._loop.call_soon_threadsafe(ev.set)

    def _on_value_changed(self, sender, args):
        """WinRT GATT Notify callback (runs on WinRT thread)."""
        try:
            buf = args.characteristic_value
            reader = DataReader.from_buffer(buf)
            data = bytes([reader.read_byte() for _ in range(buf.length)])
            hex_str = " ".join(f"{b:02X}" for b in data)
            mm, tag, err, st_bytes, cmd = parse_nf274s_frame(data)

            if tag == "STATE" and st_bytes is not None:
                self.last_s1, self.last_s0 = st_bytes
                if self.measure_mode == "idle":
                    self.laser_on = (st_bytes[1] & 0x08) != 0
                if self.on_state:
                    try:
                        self.on_state(st_bytes[0], st_bytes[1])
                    except Exception:
                        pass
                self._signal_event(self._ev_82)
                return

            if tag == "LASER_ACK":
                self._signal_event(self._ev_81)
                return

            if tag == "DISTANCE" and mm is not None:
                mode = self.measure_mode
                if mode == "stopping":
                    # Discard mid-flight 0x83 packet drained prior to 0x81 0x00 ACK
                    return
                if mode in ("single_shot", "continuous"):
                    self._rx_83_result = ("OK", mm, hex_str)
                    self._signal_event(self._ev_83)
                    return

                # Idle mode: genuine physical MEAS button press on the meter
                now = time.time()
                if self._last_phys_sig[0] == mm and (now - self._last_phys_sig[1]) < 0.35:
                    return
                self._last_phys_sig = (mm, now)
                self.laser_on = False
                self._log(f"RX nút MEAS trên thước: {mm} mm ({mm/1000:.3f} m)")
                self.on_distance(mm, hex_str)
                return

            if tag == "INVALID_READING":
                mode = self.measure_mode
                if mode == "stopping":
                    return
                if mode in ("single_shot", "continuous"):
                    self._rx_83_result = ("ERR", 0, hex_str)
                    self._signal_event(self._ev_83)
                    return
                if err:
                    self._log(f"{err} [{hex_str}]")
                return

        except Exception as e:
            self._log(f"Lỗi giải mã gói BLE: {e}")

    async def _write_raw_async(self, payload: bytes, label: str, quiet: bool = False) -> bool:
        if not self.connected or not self._write_ch:
            if not quiet:
                self._log("Chưa kết nối thước!")
            return False
        w = DataWriter()
        w.write_bytes(payload)
        res = await self._write_ch.write_value_with_result_async(
            w.detach_buffer(), GattWriteOption.WRITE_WITHOUT_RESPONSE
        )
        self._last_tx_time = time.time()
        if not quiet:
            self._log(f"TX {label}: {payload.hex(' ').upper()} (status={res.status})")
        return res.status == 0

    async def _stop_and_drain_locked(self, send_state_after: bool = True):
        """Cancel continuous loop, send CMD_LASER_OFF (81 00), and wait for 81 00 ACK to drain meter FIFO."""
        self.measure_mode = "stopping"
        task = self._cont_task
        self._cont_task = None
        if task is not None and not task.done():
            task.cancel()
            try:
                await task
            except (asyncio.CancelledError, Exception):
                pass
        if self.connected and self._write_ch and self._ev_81 is not None:
            self._ev_81.clear()
            await self._write_raw_async(CMD_LASER_OFF, "LASER_OFF_DRAIN")
            try:
                await asyncio.wait_for(self._ev_81.wait(), timeout=1.6)
            except asyncio.TimeoutError:
                pass
        self.measure_mode = "idle"
        self.laser_on = False
        if send_state_after and self.connected and self._write_ch:
            await asyncio.sleep(0.10)
            await self._write_raw_async(CMD_STATE, "STATE_SYNC", quiet=True)

    # =========================================================================
    # MODE 1: SINGLE-SHOT AUTO-OFF (ĐO 1 PHÁT · TỰ TẮT)
    # =========================================================================
    def trigger_single_measure(self):
        """1 press -> strictly 1 single reading -> laser ends OFF automatically."""
        if not self._loop or not self.connected:
            self._log("Chưa kết nối thước NF-274S!")
            return
        # Ignore duplicate taps while a single shot is already in progress
        if self.measure_mode == "single_shot":
            return

        async def _job():
            assert self._op_lock is not None and self._ev_83 is not None
            async with self._op_lock:
                if not self.connected:
                    return
                if self.measure_mode == "continuous":
                    await self._stop_and_drain_locked(send_state_after=False)
                    await asyncio.sleep(0.08)

                self.measure_mode = "single_shot"
                self.laser_on = True
                self._rx_83_result = None
                self._ev_83.clear()

                # Hardware-verified: AA 55 83 00 0D 71 ALONE turns laser ON, measures 1 distance, and turns laser OFF!
                ok = await self._write_raw_async(CMD_MEASURE, "SINGLE_83_00")
                if not ok:
                    self.measure_mode = "idle"
                    self.laser_on = False
                    return

                try:
                    await asyncio.wait_for(self._ev_83.wait(), timeout=3.5)
                except asyncio.TimeoutError:
                    self._log("Quá thời gian đo 1 phát (3.5s) — đang tắt laser...")
                    await self._stop_and_drain_locked(send_state_after=True)
                    return

                res = self._rx_83_result
                self.measure_mode = "idle"
                self.laser_on = False

                if res and res[0] == "OK":
                    _, mm, hex_str = res
                    self._log(f"RX đo 1 phát: {mm} mm ({mm/1000:.3f} m) · laser tự tắt")
                    self.on_distance(mm, hex_str)
                else:
                    self._log("Lỗi đo ('N') — hướng tia laser tới bề mặt > 5cm rồi bấm lại")

                # Quiet state sync confirms LD=False and refreshes Front/Rear reference
                await asyncio.sleep(0.12)
                if self.measure_mode == "idle" and self.connected:
                    await self._write_raw_async(CMD_STATE, "STATE_SYNC", quiet=True)

        asyncio.run_coroutine_threadsafe(_job(), self._loop)

    # =========================================================================
    # MODE 2: CONTINUOUS LIVE PREVIEW (ĐO LIÊN TIẾP — KHÔNG TỰ CHỐT)
    # =========================================================================
    def start_continuous(self):
        """Continuously updates live preview (~2.2 Hz, 1-in-flight serial loop). NEVER auto-commits!"""
        if not self._loop or not self.connected:
            self._log("Chưa kết nối thước NF-274S!")
            return
        if self.measure_mode == "continuous":
            return

        async def _job():
            assert self._op_lock is not None
            async with self._op_lock:
                if not self.connected or self.measure_mode == "continuous":
                    return
                if self._cont_task is not None and not self._cont_task.done():
                    self._cont_task.cancel()
                    try:
                        await self._cont_task
                    except (asyncio.CancelledError, Exception):
                        pass
                self.measure_mode = "continuous"
                self.laser_on = True
                self._log("Bật đo liên tiếp (chỉ hiển thị LIVE — bấm LẤY SỐ ĐO để chốt)")
                self._cont_task = self._loop.create_task(self._continuous_loop())

        asyncio.run_coroutine_threadsafe(_job(), self._loop)

    async def _continuous_loop(self):
        """Strict 1-in-flight continuous tracking loop: 0ms gap after each valid RX."""
        assert self._ev_83 is not None
        try:
            while self.measure_mode == "continuous" and self.connected and self._write_ch:
                self._rx_83_result = None
                self._ev_83.clear()
                ok = await self._write_raw_async(CMD_MEASURE, "CONT_83_00", quiet=True)
                if not ok:
                    await asyncio.sleep(0.25)
                    continue
                try:
                    await asyncio.wait_for(self._ev_83.wait(), timeout=1.8)
                except asyncio.TimeoutError:
                    await asyncio.sleep(0.12)
                    continue

                if self.measure_mode != "continuous":
                    break

                res = self._rx_83_result
                if res and res[0] == "OK":
                    _, mm, hex_str = res
                    if self.on_live_distance:
                        try:
                            self.on_live_distance(mm, hex_str)
                        except Exception:
                            pass
                    # 0ms gap -> immediate next 83 00 keeps laser tracking smoothly at max hardware speed!
                else:
                    # Transient out-of-range ('N') while sweeping: keep continuous alive, brief 120ms retry
                    await asyncio.sleep(0.12)
        except asyncio.CancelledError:
            pass
        except Exception as e:
            self._log(f"Dừng luồng đo liên tiếp: {e}")

    def stop_continuous(self):
        """Stop continuous mode cleanly, turn laser OFF, and drain any mid-flight 83 00 packet."""
        if not self._loop:
            self.measure_mode = "idle"
            self.laser_on = False
            return
        # Immediately flip mode to 'stopping' so any mid-flight RX is discarded at once
        if self.measure_mode in ("continuous", "single_shot"):
            self.measure_mode = "stopping"

        async def _job():
            assert self._op_lock is not None
            async with self._op_lock:
                await self._stop_and_drain_locked(send_state_after=True)
                self._log("Đã dừng đo & tắt laser")

        asyncio.run_coroutine_threadsafe(_job(), self._loop)

    def send_laser_on(self):
        """Turn aiming laser dot ON continuously (without taking a reading)."""
        if not self._loop or not self.connected:
            self._log("Chưa kết nối thước NF-274S!")
            return

        async def _job():
            assert self._op_lock is not None and self._ev_81 is not None
            async with self._op_lock:
                if not self.connected:
                    return
                if self.measure_mode == "continuous":
                    await self._stop_and_drain_locked(send_state_after=False)
                self._ev_81.clear()
                await self._write_raw_async(CMD_LASER_ON, "AIM_LASER_ON")
                try:
                    await asyncio.wait_for(self._ev_81.wait(), timeout=0.8)
                except asyncio.TimeoutError:
                    pass
                self.laser_on = True
                await asyncio.sleep(0.10)
                await self._write_raw_async(CMD_STATE, "STATE_SYNC", quiet=True)

        asyncio.run_coroutine_threadsafe(_job(), self._loop)

    def toggle_laser(self):
        if self.measure_mode == "continuous" or self.laser_on:
            self.stop_continuous()
        else:
            self.send_laser_on()

    def send_measure(self):
        self.trigger_single_measure()

    def send_laser_off(self):
        self.stop_continuous()

    def send_state(self):
        if not self._loop or not self.connected:
            return
        if self.measure_mode != "idle":
            return
        asyncio.run_coroutine_threadsafe(self._write_raw_async(CMD_STATE, "STATE"), self._loop)

    def send_power_off(self):
        self.measure_mode = "idle"
        self.laser_on = False
        if self._loop:
            asyncio.run_coroutine_threadsafe(self._write_raw_async(CMD_POWER_OFF, "POWER_OFF"), self._loop)
