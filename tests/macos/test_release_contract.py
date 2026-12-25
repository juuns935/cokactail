import re
import shutil
import stat
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
RELEASE_SH = REPO_ROOT / "macos" / "release.sh"
BUILD_SH = REPO_ROOT / "macos" / "build.sh"
TEAM_ID = "ABCDE12345"
DEV_ID = f"Developer ID Application: CokacRemote Test ({TEAM_ID})"
LOCAL_ID = "CokacRemote Local Signing"


def _write_exe(path: Path, content: str) -> None:
    path.write_text(textwrap.dedent(content).lstrip("\n"), encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


class MacOSReleaseContractTest(unittest.TestCase):
    def _run_release(self, env_overrides: dict[str, str | None], stub_env: dict[str, str] | None = None):
        with tempfile.TemporaryDirectory(prefix="cokacremote-release-test-") as tmp:
            root = Path(tmp)
            macos_dir = root / "macos"
            pkg_dir = macos_dir / "Packaging"
            scripts_dir = root / "tailrtc" / "scripts"
            stub_bin = root / "stub-bin"
            for d in (pkg_dir, scripts_dir, stub_bin):
                d.mkdir(parents=True, exist_ok=True)

            shutil.copy2(RELEASE_SH, macos_dir / "release.sh")
            (macos_dir / "release.sh").chmod(0o755)
            shutil.copy2(REPO_ROOT / "macos" / "Packaging" / "Info.plist", pkg_dir / "Info.plist")

            log_file = root / "calls.log"
            for helper in ("repack-dmg.py", "repack-zip.py"):
                (macos_dir / helper).write_text("pass\n", encoding="utf-8")
            _write_exe(stub_bin / "unzip", "#!/bin/bash\nexit 0\n")
            _write_exe(
                scripts_dir / "build_mbedtls_min.sh",
                f"""
                #!/bin/bash
                echo "build_mbedtls_min" >> "{log_file}"
                """,
            )
            _write_exe(
                macos_dir / "build.sh",
                f"""
                #!/bin/bash
                set -euo pipefail
                echo "build.sh SIGN_IDENTITY=${{SIGN_IDENTITY:-}} HARDENED_RUNTIME=${{HARDENED_RUNTIME:-}}" >> "{log_file}"
                app="$PWD/.build/CokacRemote.app"
                mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources/Web"
                printf 'binary' > "$app/Contents/MacOS/CokacRemote"
                printf '<html></html>' > "$app/Contents/Resources/Web/index.html"
                """,
            )
            _write_exe(
                stub_bin / "security",
                """
                #!/bin/bash
                [[ "${STUB_SECURITY_FAIL:-0}" == "1" ]] && exit 1
                printf '%s\n' "${STUB_IDENTITIES:-}"
                """,
            )
            _write_exe(
                stub_bin / "hdiutil",
                """
                #!/bin/bash
                printf 'dmg' > "${@: -1}"
                """,
            )
            _write_exe(
                stub_bin / "ditto",
                """
                #!/bin/bash
                printf 'zip' > "${@: -1}"
                """,
            )
            _write_exe(
                stub_bin / "xz",
                """
                #!/bin/bash
                cat >/dev/null
                printf 'xz'
                """,
            )
            _write_exe(
                stub_bin / "codesign",
                f"""
                #!/bin/bash
                echo "codesign $*" >> "{log_file}"
                target="${{@: -1}}"
                is_dmg=0
                [[ "$target" == *.dmg ]] && is_dmg=1
                if [[ "$1" == "--verify" ]]; then
                    [[ "$is_dmg" == "0" && "${{STUB_CODESIGN_VERIFY_APP_FAIL:-0}}" == "1" ]] && exit 1
                    [[ "$is_dmg" == "1" && "${{STUB_CODESIGN_VERIFY_DMG_FAIL:-0}}" == "1" ]] && exit 1
                    exit 0
                fi
                if [[ "$1" == "-dv" ]]; then
                    if [[ "$is_dmg" == "1" && -n "${{STUB_CODESIGN_DMG_META:-}}" ]]; then
                        printf '%s\n' "${{STUB_CODESIGN_DMG_META}}" >&2
                    else
                        printf '%s\n' "${{STUB_CODESIGN_META:-}}" >&2
                    fi
                    exit 0
                fi
                exit 0
                """,
            )
            _write_exe(
                stub_bin / "xcrun",
                f"""
                #!/bin/bash
                echo "xcrun $*" >> "{log_file}"
                target="${{@: -1}}"
                is_dmg=0
                [[ "$target" == *.dmg ]] && is_dmg=1
                if [[ "$1" == "notarytool" && "${{STUB_NOTARY_FAIL:-0}}" == "1" ]]; then
                    exit 1
                fi
                if [[ "$1" == "stapler" && "$2" == "staple" ]]; then
                    [[ "$is_dmg" == "0" && "${{STUB_STAPLE_APP_FAIL:-0}}" == "1" ]] && exit 1
                    [[ "$is_dmg" == "1" && "${{STUB_STAPLE_DMG_FAIL:-0}}" == "1" ]] && exit 1
                fi
                if [[ "$1" == "stapler" && "$2" == "validate" ]]; then
                    [[ "$is_dmg" == "0" && "${{STUB_VALIDATE_APP_FAIL:-0}}" == "1" ]] && exit 1
                    [[ "$is_dmg" == "1" && "${{STUB_VALIDATE_DMG_FAIL:-0}}" == "1" ]] && exit 1
                fi
                exit 0
                """,
            )
            _write_exe(
                stub_bin / "spctl",
                f"""
                #!/bin/bash
                echo "spctl $*" >> "{log_file}"
                if [[ "${{@: -1}}" == *.dmg ]]; then
                    [[ "${{STUB_SPCTL_DMG_FAIL:-0}}" == "1" ]] && exit 1
                else
                    [[ "${{STUB_SPCTL_APP_FAIL:-0}}" == "1" ]] && exit 1
                fi
                exit 0
                """,
            )

            default_meta = "\n".join(
                [
                    "CodeDirectory v=20500 size=100 flags=0x10000(runtime) hashes=1+2",
                    f"Authority={DEV_ID}",
                    "Timestamp=Dec 15, 2026 at 00:00:00",
                    f"TeamIdentifier={TEAM_ID}",
                ]
            )
            env = {
                "PATH": f"{stub_bin}:/usr/bin:/bin:/usr/sbin:/sbin",
                "ARCH": "arm64",
                "NOTARY_PROFILE": "cokacremote-ci",
                "APPLE_TEAM_ID": TEAM_ID,
                "STUB_IDENTITIES": f'  1) 0123456789ABCDEF "{DEV_ID}"\n     1 valid identities found',
                "STUB_CODESIGN_META": default_meta,
            }
            if stub_env:
                env.update(stub_env)
            for k, v in env_overrides.items():
                if v is None:
                    env.pop(k, None)
                else:
                    env[k] = v

            proc = subprocess.run(
                ["bash", str(macos_dir / "release.sh")],
                cwd=macos_dir,
                env=env,
                capture_output=True,
                text=True,
                check=False,
            )
            calls = log_file.read_text(encoding="utf-8") if log_file.exists() else ""
            dist_files = sorted(p.name for p in (macos_dir / "dist").glob("*")) if (macos_dir / "dist").exists() else []
            return proc, calls, dist_files

    def test_succeeds_when_signed_notarized_and_verified(self):
        proc, calls, dist_files = self._run_release({})
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn(f"SIGN_IDENTITY={DEV_ID} HARDENED_RUNTIME=1", calls)
        self.assertIn("xcrun notarytool submit", calls)
        self.assertIn("xcrun stapler validate", calls)
        self.assertIn("spctl -a -t exec -vvv", calls)
        self.assertIn("spctl -a -t open --context context:primary-signature -vvv", calls)
        self.assertTrue(any(f.endswith(".dmg") for f in dist_files))
        self.assertTrue(any(f.endswith(".zip") for f in dist_files))
        self.assertTrue(any(f.endswith(".tar.xz") for f in dist_files))

    def test_fails_before_build_on_missing_or_invalid_credentials(self):
        cases = [
            ({"NOTARY_PROFILE": None}, {}),
            ({}, {"STUB_IDENTITIES": "     0 valid identities found"}),
            ({"SIGN_IDENTITY": "-"}, {}),
            ({"APPLE_TEAM_ID": "WRONG99999"}, {}),
        ]
        for env_overrides, stub_env in cases:
            with self.subTest(env_overrides=env_overrides, stub_env=stub_env):
                proc, calls, _ = self._run_release(env_overrides, stub_env)
                self.assertNotEqual(proc.returncode, 0)
                self.assertEqual(calls, "")

    def test_fails_on_every_artifact_trust_gate(self):
        gate_flags = [
            "STUB_NOTARY_FAIL",
            "STUB_STAPLE_APP_FAIL",
            "STUB_STAPLE_DMG_FAIL",
            "STUB_CODESIGN_VERIFY_APP_FAIL",
            "STUB_CODESIGN_VERIFY_DMG_FAIL",
            "STUB_VALIDATE_APP_FAIL",
            "STUB_VALIDATE_DMG_FAIL",
            "STUB_SPCTL_APP_FAIL",
            "STUB_SPCTL_DMG_FAIL",
        ]
        for flag in gate_flags:
            with self.subTest(flag=flag):
                proc, _, _ = self._run_release({}, {flag: "1"})
                self.assertNotEqual(proc.returncode, 0)

    def test_fails_when_app_or_dmg_codesign_metadata_invalid(self):
        no_runtime = "\n".join(
            [
                "CodeDirectory v=20500 size=100 flags=0x0(none) hashes=1+2",
                f"Authority={DEV_ID}",
                "Timestamp=Dec 15, 2026 at 00:00:00",
                f"TeamIdentifier={TEAM_ID}",
            ]
        )
        proc_rt, _, _ = self._run_release({}, {"STUB_CODESIGN_META": no_runtime})
        self.assertNotEqual(proc_rt.returncode, 0)

        wrong_team = no_runtime.replace("flags=0x0(none)", "flags=0x10000(runtime)").replace(TEAM_ID, "OTHER99999")
        proc_team, _, _ = self._run_release({}, {"STUB_CODESIGN_META": wrong_team})
        self.assertNotEqual(proc_team.returncode, 0)

        dmg_no_ts = "\n".join(
            [
                "CodeDirectory v=20500 size=100 flags=0x0(none) hashes=1+2",
                f"Authority={DEV_ID}",
                f"TeamIdentifier={TEAM_ID}",
            ]
        )
        proc_dmg_ts, _, _ = self._run_release({}, {"STUB_CODESIGN_DMG_META": dmg_no_ts})
        self.assertNotEqual(proc_dmg_ts.returncode, 0)

        dmg_wrong_team = f"{dmg_no_ts}\nTimestamp=Dec 15, 2026 at 00:00:00".replace(TEAM_ID, "OTHER99999")
        proc_dmg_team, _, _ = self._run_release({}, {"STUB_CODESIGN_DMG_META": dmg_wrong_team})
        self.assertNotEqual(proc_dmg_team.returncode, 0)


class MacOSBuildSigningContractTest(unittest.TestCase):
    """macOS keeps an app's privacy permissions across updates only while its signer stays the same."""

    def _sign_with_build(self, signing_env: str | None, env_overrides: dict[str, str]):
        with tempfile.TemporaryDirectory(prefix="cokacremote-build-test-") as tmp:
            root = Path(tmp)
            macos_dir = root / "macos"
            stub_bin = root / "stub-bin"
            for d in (macos_dir, stub_bin, root / "scripts", root / "web"):
                d.mkdir(parents=True)

            shutil.copy2(BUILD_SH, macos_dir / "build.sh")
            shutil.copytree(REPO_ROOT / "macos" / "Packaging", macos_dir / "Packaging")
            for name in ("LICENSE", "NOTICE.md", "THIRD_PARTY_LICENSES.md"):
                (root / name).write_text(name, encoding="utf-8")
            if signing_env is not None:
                (root / "scripts" / "signing.env").write_text(signing_env, encoding="utf-8")

            log_file = root / "calls.log"
            _write_exe(
                stub_bin / "swift",
                """
                #!/bin/bash
                mkdir -p "$PWD/.build/products"
                printf 'binary' > "$PWD/.build/products/CokacRemote"
                [[ "$*" == *--show-bin-path* ]] && echo "$PWD/.build/products"
                exit 0
                """,
            )
            _write_exe(stub_bin / "xcrun", "#!/bin/bash\necho 15.0\n")
            _write_exe(stub_bin / "security", "#!/bin/bash\necho '     0 valid identities found'\n")
            _write_exe(stub_bin / "codesign", f'#!/bin/bash\nprintf \'%s\\n\' "$*" >> "{log_file}"\n')

            proc = subprocess.run(
                ["bash", str(macos_dir / "build.sh"), "--debug"],
                cwd=macos_dir,
                env={"PATH": f"{stub_bin}:/usr/bin:/bin:/usr/sbin:/sbin", "HOME": str(root), **env_overrides},
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            return proc.stderr, log_file.read_text(encoding="utf-8")

    def test_saved_identity_signs_every_build(self):
        stderr, calls = self._sign_with_build(f'SIGN_IDENTITY="{LOCAL_ID}"\n', {})
        self.assertIn(f"--force --sign {LOCAL_ID} ", calls)
        self.assertNotIn("WARNING", stderr)

    def test_environment_identity_wins_over_saved_identity(self):
        _, calls = self._sign_with_build(f'SIGN_IDENTITY="{LOCAL_ID}"\n', {"SIGN_IDENTITY": DEV_ID})
        self.assertIn(f"--force --sign {DEV_ID} ", calls)
        self.assertNotIn(LOCAL_ID, calls)

    def test_ad_hoc_build_warns_that_permissions_are_lost(self):
        for env_overrides in ({}, {"SIGN_IDENTITY": "-"}):
            with self.subTest(env_overrides=env_overrides):
                stderr, calls = self._sign_with_build(None, env_overrides)
                self.assertIn("--force --sign - ", calls)
                self.assertIn("WARNING", stderr)
                self.assertIn("Screen Recording", stderr)
                self.assertIn("Accessibility", stderr)


class ForkPolicyContractTest(unittest.TestCase):
    """What this fork leaves out must not come back with a TailRemote merge."""

    def _files_with(self, pattern: str) -> list[str]:
        sources = REPO_ROOT / "macos" / "Sources"
        return sorted(p.name for p in sources.rglob("*.swift") if re.search(pattern, p.read_text(encoding="utf-8")))

    def test_updates_are_never_looked_for(self):
        updater = (REPO_ROOT / "macos/Sources/CokacRemote/Updater.swift").read_text(encoding="utf-8")
        self.assertIn('static let manifestURL = URL(string: "disabled:', updater)
        self.assertEqual(self._files_with(r"AppUpdater\(\s*manifestURL"), [])
        self.assertEqual(self._files_with(r"tailremote\.com"), [])

    def test_the_host_is_not_announced_on_the_lan(self):
        self.assertEqual(self._files_with(r"NetService|DNSServiceRegister|\._tcp"), [])

    def test_nothing_is_installed_as_root(self):
        # OldRootParts takes away what earlier versions had installed.
        self.assertEqual(self._files_with(r"SMAppService\.daemon|SMJobBless|AuthorizationExecute"), ["OldRootParts.swift"])


if __name__ == "__main__":
    unittest.main()
