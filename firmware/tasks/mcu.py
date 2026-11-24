import click
import string
import sys
from invoke import task
from pathlib import Path
from typing import Optional

from bitkey import fw_version, util
from bitkey.gdb import JLinkGdbServer
from bitkey.cmsis_dap import PyOcdGdbServer
from bitkey.meson import (MesonBuild, Target)

from .lib.paths import (CONFIG_DIR, COMMANDER_BIN)
from .lib.config import (check_config, get_defaults)
from .lfs import do_backup

GDB_FLASH_CONFIG = CONFIG_DIR.joinpath("gdb_flash.txt")


@task(help={
    "chip": "Name of the target chip"
})
def chipinfo(c, chip: Optional[str] = None):
    """Print the info of the chip attached to the debugger"""
    if "darwin" in sys.platform:
        device = chip or "EFR32MG"
        c.run(f"{COMMANDER_BIN} device info --device={device}")


@task(iterable=["keep"], help={
    "platform": "Target platform",
    "jlink": "J-Link serial number",
    "force": "Skip flash erase warnings",
    "keep": "Partition to leave intact, e.g. bio_flash (repeatable)",
})
def erase(c, platform: str | None = None, jlink: str | None = None, force: bool = False,
          keep: list[str] | None = None) -> None:
    """Erases all non-bootloader regions of a target MCU."""
    platform = platform or c.platform
    # Erasing needs only the chip name, so it must not depend on a build existing.
    chip = get_defaults()[platform]["jlink_gdb_chip"]
    keep = set(keep or [])

    prompt = click.style(
        "[WARNING] Erasing flash may remove necessary files. Continue?", fg="red")
    if not force and not click.confirm(prompt):
        return

    with JLinkGdbServer(chip, GDB_FLASH_CONFIG, jlink_serial=jlink) as gdb:
        product: str = platform
        if not any(product.split("-")[0].endswith(suffix) for suffix in string.ascii_lowercase):
            # 'a' variants of products do not pass around their 'a' suffix, so add it here.
            if "-" in product:
                product = product.replace("-", "a-")
            else:
                product += "a"

        try:
            config = util.get_partition_config(product)
            if not config:
                raise RuntimeError(
                    f"Failed to find configuration for {product=}")

            if not isinstance(config, dict):
                raise TypeError("top-level YAML document must be a mapping")

            flash = config["flash"]
            if not isinstance(flash, dict):
                raise TypeError("'flash' must be a mapping")

            offset: int = flash["origin"]
            partitions = flash["partitions"]
            if not isinstance(partitions, list):
                raise TypeError("'flash.partitions' must be a list")
        except (RuntimeError, KeyError, TypeError) as e:
            raise click.ClickException(
                f"Invalid partitions configuration for {product}"
            ) from e
        names = {p.get("name", "") for p in partitions}
        if unknown := keep - names:
            raise click.ClickException(
                f"Unknown partition(s) to keep for {product}: {', '.join(sorted(unknown))}")
        for partition in partitions:
            name = partition.get("name", "")
            start_offset: int = offset
            region_size: int = util.size_to_bytes(partition.get("size"))
            offset += region_size
            if not name or name.lower() == "bootloader":
                continue
            if name in keep:
                click.echo(f"Keeping {name}")
                continue

            click.echo(
                f"Erasing {name}: offset=0x{start_offset:08X}, size={util.bytes_to_size(region_size)}")
            if not gdb.erase_range(addr=start_offset, size=region_size):
                raise click.ClickException(f"Failed to erase region: {name}")


@task(help={
    "target": "Name of target to flash. Only need this or `path`.",
    "platform": "Target platform",
    "image": "Path to image to flash. Only need this or `target`.",
    "erase": "Erase before flashing",
    "force": "Skip flash erase warnings",
    "no-backup": "Skip backup",
    "no-bootloader": "Skip auto-flashing bootloader",
    "jlink": "J-Link serial number to use",
    "serial": "CMSIS-DAP probe selector (cmsis-dap:<full serial>)",
})
def flash(c, target=None, image=None, platform=None, erase=False, force=False, no_backup=False, no_bootloader=False, jlink=None, serial=None):
    """Flashes the firmware"""
    if serial is not None:
        if jlink is not None or not serial.startswith('cmsis-dap:'):
            raise click.ClickException(
                'Use --serial=cmsis-dap:<serial> or --jlink, not both')
        if not no_backup or erase:
            raise click.ClickException(
                'CMSIS-DAP requires --no-backup and does not support --erase')
    if not no_backup:
        do_backup(c, None, jlink_serial=jlink)

    platform = platform or c.platform
    if not target:
        target = get_defaults()[platform]["target"]

    mb = MesonBuild(c, target=target, platform=platform)
    elf = mb.target_path(mb.target.elf)
    chip = mb.platform["jlink_gdb_chip"]

    def flash_server():
        if serial is not None:
            config = mb.platform.get('pyocd')
            if config is None:
                raise click.ClickException(
                    f'CMSIS-DAP is not configured for {platform}')
            return PyOcdGdbServer(config, serial.removeprefix('cmsis-dap:'), CONFIG_DIR)
        return JLinkGdbServer(chip, GDB_FLASH_CONFIG, jlink_serial=jlink)

    # Print message if specific J-Link selected
    if jlink:
        click.echo(click.style(f"Using J-Link with S/N: {jlink}", fg='green'))

    if image:
        with flash_server() as gdb:
            if not gdb.flash(Path(image)):
                raise click.ClickException(
                    f"Failed to flash {Path(image).name}")
            return

    if not hasattr(c, 'ignore_local_fw_version') or c.ignore_local_fw_version == False:
        if fw_version.get() == '0.0.0':
            click.echo(click.style(
                "WARNING: local firmware version is set to 0.0.0. This will not boot if the target has been fwup'd.", fg='yellow'))
            click.echo(click.style(
                "  To hide this warning, add the following line to invoke.json\n  \"ignore_local_fw_version\": true", fg='yellow'))

    with flash_server() as gdb:
        if erase:
            if not force and not click.confirm(click.style("[WARNING] Erasing flash will delete the "
                                                           "fingerprint sensor key, bricking this unit!\nYou must first backup your filesystem. "
                                                           "If you're unsure what to do, do not proceed.", fg='red')):
                return
            gdb.erase(elf)

        # Load the bootloader if it is required for platform targets to run
        if (
            not no_bootloader
            and mb.platform['bootloader_required'] == True
            and target != mb.platform['bootloader_image']
        ):
            loader_target = Target(target).loader(
                mb.platform["bootloader_image"])
            if loader_target:
                bl_elf = mb.target_path(loader_target.elf)
                if not gdb.flash(bl_elf):
                    raise click.ClickException(
                        f"Failed to flash {bl_elf.name}")
        if not gdb.flash(elf):
            raise click.ClickException(f"Failed to flash {elf.name}")


@task(help={
    "target": "Target application to debug with gdb",
    "platform": "Target platform to debug",
    "jlink": "J-Link serial number to use",
    "gdb_port": "GDB server TCP port to use; SWO and telnet use the next two ports",
    "kill_existing": "Kill existing J-Link processes before starting the debugger",
})
def debug(c, target=None, platform=None, jlink=None, gdb_port=2331, kill_existing=True):
    """Debug firmware using gdb"""
    platform = platform or c.platform
    if not target:
        target = get_defaults()[platform]["target"]

    # Print message if specific J-Link selected
    if jlink:
        click.echo(click.style(f"Using J-Link with S/N: {jlink}", fg='green'))

    mb = MesonBuild(c, target=target, platform=platform)
    with JLinkGdbServer(
        mb.platform["jlink_gdb_chip"],
        jlink_serial=jlink,
        gdb_port=gdb_port,
        kill_existing=kill_existing,
    ) as gdb:
        command = gdb.debug_command(mb.target_path(mb.target.elf))
        c.run(' '.join(command), pty=True)


@task(help={
    "verbose": "Print security keys and config",
})
def secinfo(c, verbose=False):
    """Print the security status of the chip"""
    if "darwin" in sys.platform:
        chip = MesonBuild(c).platform['jlink_gdb_chip']
        c.run(f"{COMMANDER_BIN} security status --device {chip}")
        if verbose:
            c.run(f"{COMMANDER_BIN} security readkey --sign --device {chip}")
            c.run(f"{COMMANDER_BIN} security readconfig --device {chip}")
    else:
        click.echo(click.style("Error: Unsupported OS", fg='red'))
