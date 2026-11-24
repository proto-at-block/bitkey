"""Tests for FWUP bundle generation and validation."""

import zipfile
from pathlib import Path
from typing import Optional

import pytest

from bitkey.fwup_bundler import (
    EFR32_DELTA_MAX_PATCH_SIZE,
    DeltaBundle,
    FwupBundler,
    FwupDeltaInfo,
    FwupParams,
    Patch,
    load_patch_signing_key,
)


def _bundle_with_patch_size(
    size: int,
    role: Optional[str],
    from_image_type: str = "dev",
) -> DeltaBundle:
    return DeltaBundle(
        a2b=Patch(
            path=Path("a2b.patch"),
            size=size,
            role=role,
            from_image_type=from_image_type,
        ),
        b2a=Patch(
            path=Path("b2a.patch"),
            size=1,
            role=role,
            from_image_type=from_image_type,
        ),
        zip_file=Path("bundle.zip"),
    )


def _write_patch_key(base_dir: Path, key_prefix: str, key_type: str, content: str) -> None:
    (base_dir / f"{key_prefix}-patch-signing-key-{key_type}.1.priv.pem").write_text(content)


def test_delta_bundle_allows_patch_at_uxc_limit():
    bundle = _bundle_with_patch_size(104 * 1024, "uxc")

    assert bundle.valid
    assert bundle.invalid_details == []


def test_delta_bundle_rejects_patch_above_uxc_limit():
    bundle = _bundle_with_patch_size((104 * 1024) + 1, "uxc")

    assert not bundle.valid
    assert bundle.invalid_details == ["uxc: a2b.patch=106497 (limit 106496)"]


def test_delta_bundle_allows_patch_at_core_limit():
    bundle = _bundle_with_patch_size(EFR32_DELTA_MAX_PATCH_SIZE, "core")

    assert bundle.valid
    assert bundle.invalid_details == []


def test_delta_bundle_rejects_patch_above_core_limit():
    bundle = _bundle_with_patch_size(EFR32_DELTA_MAX_PATCH_SIZE + 1, "core")

    assert not bundle.valid
    assert bundle.invalid_details == [
        f"core: a2b.patch={EFR32_DELTA_MAX_PATCH_SIZE + 1} (limit {EFR32_DELTA_MAX_PATCH_SIZE})"
    ]


def test_delta_bundle_allows_core_mfgtest_patch_at_limit():
    bundle = _bundle_with_patch_size(
        168 * 1024,
        "core",
        from_image_type="mfgtest-dev",
    )

    assert bundle.valid
    assert bundle.invalid_details == []


def test_delta_bundle_rejects_core_mfgtest_patch_above_limit():
    bundle = _bundle_with_patch_size(
        (168 * 1024) + 1,
        "core",
        from_image_type="mfgtest-dev",
    )

    assert not bundle.valid
    assert bundle.invalid_details == ["core: a2b.patch=172033 (limit 172032)"]


def test_delta_bundle_allows_single_mcu_mfgtest_patch_at_limit():
    bundle = _bundle_with_patch_size(
        168 * 1024,
        None,
        from_image_type="mfgtest-dev",
    )

    assert bundle.valid
    assert bundle.invalid_details == []


def test_delta_bundle_allows_single_mcu_patch_at_limit():
    bundle = _bundle_with_patch_size(EFR32_DELTA_MAX_PATCH_SIZE, None)

    assert bundle.valid
    assert bundle.invalid_details == []


def test_delta_bundle_rejects_single_mcu_patch_above_limit():
    bundle = _bundle_with_patch_size(EFR32_DELTA_MAX_PATCH_SIZE + 1, None)

    assert not bundle.valid
    assert bundle.invalid_details == [
        f"single: a2b.patch={EFR32_DELTA_MAX_PATCH_SIZE + 1} (limit {EFR32_DELTA_MAX_PATCH_SIZE})"
    ]


@pytest.mark.parametrize("image_type", ["mfgtest-dev", "mfgtest-foo"])
def test_load_patch_signing_key_maps_mfgtest_variants_to_dev_key(tmp_path: Path, image_type: str):
    key_dir = tmp_path / "keys"
    key_dir.mkdir()
    _write_patch_key(key_dir, "w3a-core", "dev", "dev-key-content")
    _write_patch_key(key_dir, "w3a-core", "prod", "prod-key-content")

    assert load_patch_signing_key(
        image_type=image_type,
        version="1.2.3",
        product="w3a",
        base_directory=str(key_dir),
    ) == "dev-key-content"


def test_load_patch_signing_key_uses_env_key_for_mfgtest_prod(monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setenv("DELTA_PATCH_SIGNING_KEY_PROD", "prod-env-key")

    assert load_patch_signing_key(
        image_type="mfgtest-prod",
        version="1.2.3",
        product="w3a",
    ) == "prod-env-key"


def test_load_patch_signing_key_uses_dev_key_for_w1a_pre_1_0_52(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    key_dir = tmp_path / "keys"
    key_dir.mkdir()
    _write_patch_key(key_dir, "w1a", "dev", "w1a-dev-key-content")
    _write_patch_key(key_dir, "w1a", "prod", "w1a-prod-key-content")
    monkeypatch.setenv("DELTA_PATCH_SIGNING_KEY_PROD", "env-prod-key")

    assert load_patch_signing_key(
        image_type="prod",
        version="1.0.51",
        product="w1a",
        base_directory=str(key_dir),
    ) == "w1a-dev-key-content"


def test_generate_full_replaces_archive_symlink_without_overwriting_target(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
):
    bundle_dir = tmp_path / "bundle"
    archive_path = tmp_path / "bundle.zip"
    marker = tmp_path / "marker"
    marker.write_bytes(b"do not overwrite")
    archive_path.symlink_to(marker)
    monkeypatch.setattr(
        FwupParams,
        "from_product",
        lambda _product: FwupParams("", 0, 0, 0, 0),
    )

    bundler = FwupBundler("w1a", "dvt", "dev")
    bundler.generate_full(bundle_dir, [], "1.2.3")

    assert not archive_path.is_symlink()
    assert marker.read_bytes() == b"do not overwrite"


def test_generate_delta_replaces_archive_for_next_hardware_revision(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
):
    monkeypatch.setattr(
        FwupParams,
        "from_product",
        lambda _product: FwupParams("", 0, 0, 0, 0),
    )
    delta_info = FwupDeltaInfo("1.2.2", "1.2.3", tmp_path, tmp_path)
    output_dir = tmp_path / "output"

    def generate_for_revision(hardware_revision: str):
        bundler = FwupBundler("w1a", hardware_revision, "dev")

        def generate_patch(
            _from_slot, _to_slot, patch_name, _info, bundle_dir, params, _key
        ):
            patch_path = Path(bundle_dir) / f"{params[patch_name]}.signed.patch"
            patch_path.write_bytes(b"patch")
            return Patch(patch_path, patch_path.stat().st_size)

        monkeypatch.setattr(
            bundler, "_generate_patch_and_copy_sig", generate_patch
        )
        return bundler.generate_delta(delta_info, output_dir, "key")

    first_bundle = generate_for_revision("dvt")
    second_bundle = generate_for_revision("evt")

    assert first_bundle.zip_file == second_bundle.zip_file
    with zipfile.ZipFile(second_bundle.zip_file) as archive:
        archived_files = set(archive.namelist())
    assert "w1a-evt-a-to-b.signed.patch" in archived_files
    assert "w1a-dvt-a-to-b.signed.patch" not in archived_files
