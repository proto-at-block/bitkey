#!/usr/bin/env python3
"""Power-cycles the bench's NFC reader through its Acroname USBHub3+.

The PN533 stops answering once it has been powered for long enough, so every
run starts it cold. The reader's hub port is found on the first run on a bench
and recorded in ~/.cache/wallet-hil-nfc-acroname-port; later runs reuse it, and
find it again if the reader is no longer there.

A port is only cut if nothing but the reader is enumerated on it. A reader that
has hung does not enumerate, so finding one means cycling every empty port; on
a W3 bench one of those carries the DUT's charger, which rides out the cut on
its battery.

The job needs write access to the hub's BrainStem stem (USB 24ff:0013), and
the kernel's pn533_usb driver must be blacklisted, or it claims the reader as
soon as it comes back.
"""

import sys
import time
from pathlib import Path

import brainstem
from brainstem.result import Result

READER = (0x04CC, 0x2533)  # PN533
STATE = Path.home() / ".cache" / "wallet-hil-nfc-acroname-port"
OFF_SECONDS = 2
ENUMERATION_TIMEOUT_SECONDS = 15


def check(error: int, action: str) -> None:
    """Exits if a BrainStem call failed."""
    if error != Result.NO_ERROR:
        sys.exit(f"Acroname hub: {action} failed with BrainStem error {error}")


def devices(hub_serial: int) -> dict[int, list[tuple[int, int]]]:
    """Returns the ``(vid, pid)`` of each device enumerated on the hub, by port."""
    result = brainstem.discover.getDownstreamDevices()
    if result.error == Result.NOT_FOUND:
        return {}
    check(result.error, "listing its devices")
    ports: dict[int, list[tuple[int, int]]] = {}
    for device in result.value:
        if device.hub_serial_number == hub_serial:
            ports.setdefault(device.hub_port, []).append((device.id_vendor, device.id_product))
    return ports


def power_cycle(hub: brainstem.stem.USBHub3p, ports: list[int]) -> None:
    """Cuts power and data to the ports, then restores them."""
    for port in ports:
        check(hub.usb.setPortDisable(port), f"disabling port {port}")
    time.sleep(OFF_SECONDS)
    for port in ports:
        check(hub.usb.setPortEnable(port), f"enabling port {port}")


def wait_for_reader(hub_serial: int, ports: list[int]) -> int | None:
    """Returns the port among ``ports`` where the reader enumerates, if it does in time."""
    deadline = time.monotonic() + ENUMERATION_TIMEOUT_SECONDS
    while time.monotonic() < deadline:
        found = [port for port, ids in devices(hub_serial).items() if port in ports and READER in ids]
        if found:
            return found[0]
        time.sleep(0.5)
    return None


def cycle_recorded(hub: brainstem.stem.USBHub3p, hub_serial: int, port: int) -> bool:
    """Power-cycles the recorded port. False if the reader is no longer on it."""
    if any(ids != READER for ids in devices(hub_serial).get(port, [])):
        return False
    power_cycle(hub, [port])
    return wait_for_reader(hub_serial, [port]) == port


def find_and_cycle(hub: brainstem.stem.USBHub3p, hub_serial: int) -> int:
    """Finds the reader's port, power-cycling it on the way."""
    enumerated = devices(hub_serial)
    candidates = [port for port, ids in enumerated.items() if READER in ids]
    if len(candidates) > 1:
        sys.exit(f"More than one NFC reader on the Acroname hub, on ports {candidates}")
    if not candidates:
        candidates = [port for port in range(hub.NUMBER_OF_USB_PORTS) if port not in enumerated]
    power_cycle(hub, candidates)
    port = wait_for_reader(hub_serial, candidates)
    if port is None:
        sys.exit(f"No NFC reader came up on Acroname hub {hub_serial:08X} (ports tried: {candidates})")
    return port


def kernel_driver() -> str | None:
    """Returns the kernel driver that has claimed the reader, if any."""
    for driver in Path("/sys/bus/usb/devices").glob("*:1.0/driver"):
        device = driver.parent.resolve().parent
        ids = [(device / name).read_text() for name in ("idVendor", "idProduct")]
        if tuple(int(value, 16) for value in ids) == READER:
            return driver.resolve().name
    return None


def recorded_port() -> int | None:
    """Returns the reader's port recorded by an earlier run, if any."""
    try:
        return int(STATE.read_text())
    except (FileNotFoundError, ValueError):
        return None


def record_port(port: int) -> None:
    """Records the reader's port for later runs."""
    STATE.parent.mkdir(parents=True, exist_ok=True)
    STATE.write_text(f"{port}\n")


def main() -> None:
    specs = brainstem.discover.findAllModules(brainstem.link.Spec.USB)
    hubs = [spec for spec in specs if spec.model == brainstem.defs.MODEL_USBHUB_3P]
    if len(hubs) != 1:
        sys.exit(f"Expected one Acroname USBHub3+ on the bench, found {len(hubs)}")
    hub = brainstem.stem.USBHub3p()
    check(hub.connectFromSpec(hubs[0]), "connecting")
    try:
        hub_serial = hubs[0].serial_number
        port = recorded_port()
        if port is None or not cycle_recorded(hub, hub_serial, port):
            port = find_and_cycle(hub, hub_serial)
            record_port(port)
    finally:
        hub.disconnect()
    print(f"NFC reader power-cycled on Acroname port {port} (recorded in {STATE})")
    driver = kernel_driver()
    if driver:
        sys.exit(f"The kernel's {driver} driver has claimed the NFC reader, so nfcpy cannot "
                 f"open it; blacklist {driver} in /etc/modprobe.d")


if __name__ == "__main__":
    main()
