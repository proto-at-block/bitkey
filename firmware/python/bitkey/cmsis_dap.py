import hashlib
import os
import pathlib
import re
import signal
import socket
import subprocess
import sys
import tempfile
import time

import click


# Run raw probe access in a child so libusb sees the same environment as pyOCD.
_PROBE_COMMAND = """
import os, sys, time
from pyocd.core.session import Session
from pyocd.coresight.dap import DPConnector
from pyocd.probe.cmsis_dap_probe import CMSISDAPProbe

serial, action, address, mask, expected = sys.argv[1:]
probes = [p for p in CMSISDAPProbe.get_all_connected_probes()
          if p.unique_id == serial]
if len(probes) != 1:
    raise RuntimeError('Expected one CMSIS-DAP probe with the exact serial')
probe = probes[0]
probe.session = Session(probe, auto_open=False, options={
    'target_override': 'cortex_m', 'no_config': True, 'user_script': os.devnull})
try:
    probe.open()
    probe.connect(probe.Protocol.SWD)
    probe.set_clock(1000000)
    probe._link.set_deferred_transfer(False)
    probe._link._protocol.transfer_configure(wait_retry=16384)
    DPConnector(probe).connect()
    probe.write_dp(0, 0x1E)
    probe.write_dp(4, 0x50000000)
    for _ in range(100):
        if probe.read_dp(4) & 0xA0000000 == 0xA0000000:
            break
    else:
        raise RuntimeError('Target did not acknowledge debug power-up')
    probe.write_dp(8, 0)
    probe.write_ap(0, 0x23000052)
    def read(address):
        probe.write_ap(4, address)
        return probe.read_ap(12)
    def write(address, value):
        probe.write_ap(4, address)
        probe.write_ap(12, value)
    if read(int(address)) & int(mask) != int(expected):
        raise RuntimeError('Probe is connected to the wrong target MCU')
    if action == 'release':
        read(0xE000EDF0)
        write(0xE000EDFC, 0)
        write(0xE000EDF0, 0xA05F0000)
        write(0xE000ED0C, 0x05FA0004)
        time.sleep(0.1)
        dhcsr, demcr = read(0xE000EDF0), read(0xE000EDFC)
        if dhcsr & 0xFFFF or dhcsr & 0xA0000 or not dhcsr & 0x2000000 or demcr & 0xFF1:
            raise RuntimeError('Target reset/debug release did not verify')
finally:
    try:
        probe.disconnect()
    finally:
        probe.close()
"""


class PyOcdGdbServer:
    """Flash a W3 through one explicitly selected CMSIS-DAP probe."""

    def __init__(self, config, serial, config_dir):
        self.chip = config['target']
        self.gdb_port = 2331
        self.gdb_client = 'arm-none-eabi-gdb'
        self.config_dir = pathlib.Path(config_dir)
        self.config = config
        self.serial = serial
        self.pack = self.config_dir.parent.joinpath(
            'build', 'cmsis-packs', config['pack']['filename'])
        self.environment = os.environ.copy()
        if sys.platform == 'darwin' and pathlib.Path('/opt/homebrew/lib/libusb-1.0.dylib').exists():
            self.environment['DYLD_LIBRARY_PATH'] = os.pathsep.join(filter(None, [
                '/opt/homebrew/lib', self.environment.get('DYLD_LIBRARY_PATH')]))
        self.server_process = None
        self.log = None

    def _probe(self, action):
        identity = [str(self.config[key]) for key in ('address', 'mask', 'value')]
        subprocess.run([sys.executable, '-c', _PROBE_COMMAND, self.serial, action, *identity],
                       check=True, timeout=30, env=self.environment)

    def __enter__(self):
        if re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]*', self.serial) is None:
            raise click.ClickException('Use the full CMSIS-DAP serial; wildcards are not supported')
        if not self.pack.is_file():
            raise click.ClickException('CMSIS pack is missing; run `inv install.cmsis-packs`')
        if hashlib.sha256(self.pack.read_bytes()).hexdigest() != self.config['pack']['sha256']:
            raise click.ClickException('CMSIS pack SHA-256 mismatch; run `inv install.cmsis-packs`')
        for port in (self.gdb_port, self.gdb_port + 1):
            with socket.socket() as sock:
                if sock.connect_ex(('localhost', port)) == 0:
                    raise click.ClickException(f'GDB server port {port} is already in use')
        self._probe('check')
        self.log = tempfile.TemporaryFile()
        try:
            self.server_process = subprocess.Popen([
                'pyocd', 'gdbserver', '--no-config', '--no-wait', '--persist',
                '--probe', f'cmsisdap:{self.serial}', '--target', self.chip,
                '--pack', str(self.pack), '--script', str(self.config_dir / 'pyocd_user_script.py'),
                '-O', 'auto_unlock=false', '-O', 'pack.debug_sequences.enable=false',
                '-O', 'resume_on_disconnect=false',
                '--port', str(self.gdb_port), '--telnet-port', str(self.gdb_port + 1),
            ], stdout=self.log, stderr=subprocess.STDOUT, env=self.environment)
            deadline = time.monotonic() + 30
            while time.monotonic() < deadline:
                if self.server_process.poll() is not None:
                    self.log.seek(0)
                    raise click.ClickException(self.log.read().decode(errors='replace'))
                with socket.socket() as sock:
                    sock.settimeout(0.2)
                    if sock.connect_ex(('localhost', self.gdb_port)) == 0:
                        return self
                time.sleep(0.1)
            raise click.ClickException('Timed out waiting for pyOCD')
        except BaseException:
            self.__exit__(*sys.exc_info())
            raise

    def flash(self, image):
        if self.server_process is None or self.server_process.poll() is not None:
            raise click.ClickException('No active pyOCD server owned by this flash')
        try:
            output = subprocess.check_output([
                self.gdb_client, '-q', '--batch',
                f'--command={self.config_dir / "gdb_flash_pyocd.txt"}', str(image.absolute()),
            ], stderr=subprocess.STDOUT, timeout=180).decode(errors='replace')
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
            click.echo(error.output)
            return False
        sections = re.findall(r'^Section .+$', output, re.MULTILINE)
        registers = dict(re.findall(r'^([0-9a-f]{8}):\s+([0-9a-f]{8})', output, re.MULTILINE))
        dhcsr = int(registers.get('e000edf0', '0'), 16)
        demcr = int(registers.get('e000edfc', 'ffffffff'), 16)
        if (not sections or any(not line.endswith(': matched.') for line in sections)
                or dhcsr & 0x2020000 != 0x2020000 or demcr & 0xFF1):
            click.echo(output)
            return False
        click.echo(click.style(f'Flashed {image.name}', fg='green'))
        return True

    def __exit__(self, exc_type, exc_value, traceback):
        try:
            if self.server_process is not None:
                if self.server_process.poll() is None:
                    self.server_process.send_signal(signal.SIGINT)
                    try:
                        self.server_process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        self.server_process.kill()
                        self.server_process.wait(timeout=5)
                # Release only after pyOCD has closed its USB/debug session.
                self._probe('release')
        except Exception as error:
            if exc_type is None:
                raise
            click.echo(f'CMSIS-DAP cleanup failed: {error}', err=True)
        finally:
            if self.log is not None:
                self.log.close()
