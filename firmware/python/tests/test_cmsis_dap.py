"""CMSIS-DAP flashing tests; all debugger and USB access is mocked."""

import hashlib
import pathlib
import runpy
import sys
import tempfile
import types
import unittest
from unittest.mock import Mock, patch

import click

from tasks import mcu
from bitkey import cmsis_dap


CONFIG_DIR = pathlib.Path(__file__).resolve().parents[2] / 'config'
CONFIG = {
    'target': 'STM32U585ZITx', 'address': 0xE0044000,
    'mask': 0xFFF, 'value': 0x482,
    'pack': {'filename': 'test.pack', 'sha256': hashlib.sha256(b'pack').hexdigest()},
}


class TestCmsisDap(unittest.TestCase):
    def test_flash_preserves_jlink_and_programs_cmsis_loader_before_application(self):
        platform = {'jlink_gdb_chip': 'STM32U585ZI', 'pyocd': CONFIG,
                    'bootloader_required': True, 'bootloader_image': 'loader'}
        build = Mock(platform=platform)
        build.target.elf = pathlib.Path('app.elf')
        build.target_path.side_effect = lambda name: pathlib.Path(name)
        context = Mock(platform='w3-uxc', ignore_local_fw_version=True)
        for selector in (None, 'cmsis-dap:EXACT'):
            server = Mock()
            server.__enter__ = Mock(return_value=server)
            server.__exit__ = Mock(return_value=False)
            with patch.object(mcu, 'MesonBuild', return_value=build), \
                    patch.object(mcu, 'JLinkGdbServer', return_value=server) as jlink, \
                    patch.object(mcu, 'PyOcdGdbServer', return_value=server) as cmsis:
                mcu.flash.body(context, target='w3a-uxc-pdvt-app-a-dev',
                               serial=selector, no_backup=True)
                backend = jlink if selector is None else cmsis
                backend.assert_called_once()
                if selector:
                    cmsis.assert_called_once_with(CONFIG, 'EXACT', mcu.CONFIG_DIR)
                images = [call.args[0] for call in server.flash.call_args_list]
                self.assertEqual(len(images), 2)
                self.assertIn('loader', images[0].name)
                self.assertEqual(images[1], pathlib.Path('app.elf'))

    def test_unsupported_options_refuse_before_backup_or_hardware(self):
        for options in ({'jlink': '123'}, {}, {'no_backup': True, 'erase': True}):
            with self.subTest(options=options), patch.object(mcu, 'do_backup') as backup, \
                    patch.object(mcu, 'MesonBuild') as build:
                with self.assertRaises(click.ClickException):
                    mcu.flash.body(Mock(), serial='cmsis-dap:EXACT', **options)
                backup.assert_not_called()
                build.assert_not_called()

    def test_pack_and_serial_validation_precede_probe_access(self):
        with tempfile.TemporaryDirectory() as directory:
            pack = pathlib.Path(directory) / 'test.pack'
            pack.write_bytes(b'corrupt')
            for serial in ('*', 'EXACT'):
                server = cmsis_dap.PyOcdGdbServer(CONFIG, serial, CONFIG_DIR)
                server.pack = pack
                with patch.object(server, '_probe') as probe:
                    with self.assertRaises(click.ClickException):
                        server.__enter__()
                    probe.assert_not_called()

    def test_flash_requires_matched_sections_and_verified_reset_catch(self):
        prefix = 'e000edf0: 02020003\ne000edfc: 00100000\n'
        for output, expected in ((prefix + 'Section .text: matched.\n', True),
                                 (prefix + 'Section .text: MIS-MATCHED!\n', False),
                                 ('Section .text: matched.\n', False), ('', False)):
            server = cmsis_dap.PyOcdGdbServer(CONFIG, 'EXACT', CONFIG_DIR)
            server.server_process = Mock()
            server.server_process.poll.return_value = None
            with self.subTest(output=output), \
                    patch.object(cmsis_dap.subprocess, 'check_output', return_value=output.encode()):
                self.assertEqual(server.flash(pathlib.Path('app.elf')), expected)

    def test_cleanup_stops_owned_server_before_releasing_target(self):
        server = cmsis_dap.PyOcdGdbServer(CONFIG, 'EXACT', CONFIG_DIR)
        server.server_process = Mock()
        server.server_process.poll.return_value = None
        calls = Mock()
        calls.attach_mock(server.server_process, 'process')
        with patch.object(server, '_probe') as probe:
            calls.attach_mock(probe, 'probe')
            server.__exit__(None, None, None)
        names = [call[0] for call in calls.mock_calls]
        self.assertLess(names.index('process.wait'), names.index('probe'))
        probe.assert_called_once_with('release')

    def test_raw_identity_check_does_not_write_target_and_release_verifies_reset(self):
        for action, identity in (('check', 0x482), ('release', 0x482), ('check', 0x450)):
            probe = Mock(unique_id='EXACT')
            probe.Protocol.SWD = 1
            probe.read_dp.return_value = 0xA0000000
            probe.read_ap.side_effect = [identity, 0, 0x02000000, 0]
            modules = {}
            for name in ('pyocd.core.session', 'pyocd.coresight.dap',
                         'pyocd.probe.cmsis_dap_probe'):
                modules[name] = types.ModuleType(name)
            modules['pyocd.core.session'].Session = Mock()
            modules['pyocd.coresight.dap'].DPConnector = Mock()
            modules['pyocd.probe.cmsis_dap_probe'].CMSISDAPProbe = Mock()
            modules['pyocd.probe.cmsis_dap_probe'].CMSISDAPProbe.get_all_connected_probes.return_value = [probe]
            argv = ['probe', 'EXACT', action, str(0xE0044000), str(0xFFF), str(0x482)]
            with self.subTest(action=action, identity=identity), patch.dict(sys.modules, modules), \
                    patch.object(sys, 'argv', argv), patch('time.sleep'):
                if identity != 0x482:
                    with self.assertRaisesRegex(RuntimeError, 'wrong target'):
                        exec(cmsis_dap._PROBE_COMMAND, {})
                else:
                    exec(cmsis_dap._PROBE_COMMAND, {})
            writes = [call.args[1] for call in probe.write_ap.call_args_list if call.args[0] == 12]
            self.assertEqual(writes, [0, 0xA05F0000, 0x05FA0004] if action == 'release' else [])
            probe._link._protocol.transfer_configure.assert_called_once_with(wait_retry=16384)
            probe.disconnect.assert_called_once()
            probe.close.assert_called_once()

    def test_retry_budget_is_set_before_core_discovery(self):
        target, sequence = Mock(), Mock()
        hook = runpy.run_path(str(CONFIG_DIR / 'pyocd_user_script.py'))
        hook['will_init_target'](target, sequence)
        after, (_, callback) = sequence.insert_after.call_args.args
        self.assertEqual(after, 'dp_init')
        callback()
        target.session.probe._link._protocol.transfer_configure.assert_called_once_with(
            wait_retry=16384)

    def test_geometry_repair_is_limited_to_the_pinned_efr32_layout(self):
        for part in ('EFR32MG24B010F1536IM48', 'STM32U585ZITx'):
            region = types.SimpleNamespace(start=0x08000000, length=0x180000,
                                           sector_size=0x2000, page_size=0x3000)
            target = Mock(part_number=part)
            target.memory_map.iter_matching_regions.return_value = [region]
            hook = runpy.run_path(str(CONFIG_DIR / 'pyocd_user_script.py'),
                                  init_globals={'target': target, 'MemoryType': Mock()})
            if part.startswith('EFR32'):
                hook['did_connect']()
                self.assertEqual(region.page_size, 0x2000)
            else:
                with self.assertRaises(ValueError):
                    hook['did_connect']()
