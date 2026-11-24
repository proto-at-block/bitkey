import shlex
from types import SimpleNamespace

import pytest

# The build entry point initializes Invoke tasks before importing bitkey.meson.
import tasks  # noqa: F401
from bitkey.meson import BuildVariant, MesonBuild, Target


@pytest.mark.parametrize(
    ("target", "expected_variant"),
    (
        ("w1a-dev-board-rev-0-app-a-prod", BuildVariant.PROD),
        ("w1a-dev-board-rev-0-app-a-prod.signed.elf", BuildVariant.PROD),
        ("w1a-dev-board-rev-0-app-a-dev.signed.elf", BuildVariant.DEV),
        ("w3a-core-pdvt-app-a-mfgtest-dev.signed.elf", BuildVariant.DEV),
        ("w3a-core-pdvt-app-a-mfgtest-prod.signed.elf", BuildVariant.DEV),
    ),
)
def test_target_variant_uses_build_environment_suffix(target, expected_variant):
    assert Target(target).variant == expected_variant


def test_manufacturing_production_gate_resets_between_build_passes(monkeypatch, tmp_path):
    commands = []
    ctx = SimpleNamespace(run=commands.append, chip_id="", enable_sysview=False)
    builder = MesonBuild(
        ctx, platform="w3-core", build_dir=tmp_path, target="w3a-core-pdvt-app-a-dev"
    )
    built_targets = []
    monkeypatch.setattr(
        builder,
        "_build_firmware",
        lambda targets, *_: built_targets.extend(targets),
    )
    # Reuse the same build directory across production and development passes.
    # Keep the user's benchmark opt-in intact so returning to dev can use it.
    for suffix, config_prod, config_mfgtest_prod in (
        ("dev", "false", "false"),
        ("mfgtest-dev", "false", "false"),
        ("mfgtest-prod", "false", "true"),
        ("dev", "false", "false"),
        ("prod", "true", "false"),
        ("dev", "false", "false"),
    ):
        builder._target = f"w3a-core-pdvt-app-a-{suffix}"
        builder.build_firmware()
        options = shlex.split(commands[-1])
        assert f"-Dconfig_prod={config_prod}" in options
        assert f"-Dconfig_mfgtest_prod={config_mfgtest_prod}" in options
        assert ("-Denable_change_commitment_command=false" in options) == (
            config_prod == "true" or config_mfgtest_prod == "true"
        )
        assert not any(
            option.startswith("-Denable_change_commitment_benchmark=")
            for option in options
        )
        assert built_targets[-1] == f"{builder._target}.signed.elf"
