"""Offline MSI output and failure-diagnostic regression. Never runs installer/native tasks.

Usage: py -3 scripts/test_msi_build_isolation.py <ASCII staged app/compose>
"""
from __future__ import annotations

import ctypes
from ctypes import wintypes
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import uuid

ROOT = Path(__file__).resolve().parents[1]
INIT = """
gradle.beforeProject { p ->
    if (p.path == ':ui') p.layout.buildDirectory.set(new File(System.getenv('LUNARIS_TEST_OUT')))
}
gradle.projectsEvaluated { g ->
    def p = g.rootProject.project(':ui')
    def task = p.tasks.named('packageMsi').get()
    def actual = task.destinationDir.get().asFile.canonicalFile
    println('RESOLVED_MSI_DIRECTORY=' + actual.path)
    if (actual != new File(System.getenv('LUNARIS_TEST_EXPECT')).canonicalFile)
        throw new GradleException('packageMsi still points at the previous output: ' + actual)
    p.tasks.register('testMsiOutputOnly') {
        doLast {
            // Operate exclusively on the canonical test directory verified above.
            p.delete(actual)
            actual.mkdirs()
            new File(actual, 'new-package-output.txt').text = 'only a test, not a package'
        }
    }
}
"""
LOG_TEST = r"""
param($Root,$Dir)
$ErrorActionPreference='Stop'
. (Join-Path $Root 'scripts/gradle_release_log.ps1')
$native = (Get-Process -Id $PID).Path
$stub = Join-Path $Dir 'simulated-gradle.ps1'
@"
Write-Output 'FAILURE: Build failed with an exception.'
Write-Output '* What went wrong:'
Write-Output "Execution failed for task ':ui:packageMsi'."
Write-Output '> Unable to delete directory fixture-msi'
Write-Output '    - fixture-msi/lunaris-payload.msi'
exit 1
"@ | Set-Content -LiteralPath $stub
$log = Join-Path $Dir 'gradle-actual-cause.log'
$rejected=$false
try {
    Invoke-LunarisReleaseGradle -Executable $native -Arguments @('-NoProfile','-File',$stub) -Log $log
} catch {
    $msg=$_.Exception.Message
    if ($msg -notmatch 'packageMsi' -or $msg -notmatch 'lunaris-payload\.msi' -or !$msg.Contains($log)) {throw}
    $rejected=$true
}
if (!$rejected -or !(Test-Path -LiteralPath $log) -or !([IO.File]::ReadAllText($log).Contains('Unable to delete'))) {
    throw 'The Gradle error was not correctly diagnosed and persisted.'
}
'Gradle failure includes the task, filename and local log path.'
"""


def check(stage):
    assert os.name == "nt"
    stage = stage.resolve()
    assert str(stage).isascii() and (stage / "gradlew.bat").is_file(), "Pass the existing ASCII staged app/compose"
    expected_script = ROOT / "app/compose/ui/build.gradle.kts"
    assert (stage / "ui/build.gradle.kts").read_text("utf-8") == expected_script.read_text("utf-8"), "Stage needs the current UI Gradle configuration"
    with tempfile.TemporaryDirectory(prefix="lunaris-msi-lock-test-") as work:
        scratch = Path(work).resolve()
        ui_build = scratch / "ui-build"
        legacy = ui_build / "compose/binaries/main/msi/lunaris-payload.msi"
        legacy.parent.mkdir(parents=True)
        legacy.write_bytes(b"fixture held open throughout the Gradle dry run")
        run = uuid.uuid4().hex
        expected = ui_build / "compose/isolated-msi" / run
        init = scratch / "output.init.gradle"
        init.write_text(INIT, "utf-8")
        env = dict(os.environ, LUNARIS_TEST_OUT=str(ui_build), LUNARIS_TEST_EXPECT=str(expected))
        jbr = Path(r"C:\Program Files\Android\Android Studio\jbr")
        if (jbr / "bin/java.exe").is_file():
            env["JAVA_HOME"] = str(jbr)
        env.setdefault("ANDROID_HOME", str(Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk"))
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel.CreateFileW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, ctypes.c_void_p,
                                      wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE]
        kernel.CreateFileW.restype = wintypes.HANDLE
        kernel.CloseHandle.argtypes = [wintypes.HANDLE]
        handle = kernel.CreateFileW(str(legacy), 0x80000000, 0, None, 3, 0, None)
        assert handle not in (None, ctypes.c_void_p(-1).value)
        try:
            try:
                legacy.unlink()
            except PermissionError:
                pass  # Reproduced the exact legacy Windows file-sharing failure.
            else:
                raise AssertionError("The previous MSI was not exclusively locked")
            args = [str(stage / "gradlew.bat"), "-p", str(stage), "--offline", "--no-build-cache",
                    "--console=plain", "-I", str(init), "-Plunaris.msiRunId=" + run]
            def gradle(*extra):
                return subprocess.run([*args, *extra], env=env, stdout=subprocess.PIPE,
                                      stderr=subprocess.STDOUT, encoding="utf-8", errors="replace")
            proc = gradle(":ui:packageMsi", "--dry-run")
            if proc.returncode == 0:
                expected.mkdir(parents=True)
                (expected / "previous-fixture.txt").write_text("only test scratch")
                probe = gradle(":ui:testMsiOutputOnly")
                if probe.returncode:
                    raise RuntimeError(probe.stdout)
                assert (expected / "new-package-output.txt").is_file()
                assert not (expected / "previous-fixture.txt").exists()
        finally:
            kernel.CloseHandle(handle)
        if proc.returncode:
            raise RuntimeError("\n".join(proc.stdout.splitlines()[-32:]))
        assert ":ui:packageMsi SKIPPED" in proc.stdout and f"RESOLVED_MSI_DIRECTORY={expected}" in proc.stdout
        assert legacy.read_bytes() == b"fixture held open throughout the Gradle dry run"
        print("Reproduced the old sharing error; the real packageMsi dry-run selects an isolated output and Gradle can clean/write it while the old MSI stays locked.", flush=True)
        test_script = scratch / "test-error.ps1"
        test_script.write_text(LOG_TEST, "utf-8")
        exe = shutil.which("pwsh") or shutil.which("powershell")
        assert exe
        subprocess.run([exe, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(test_script),
                        str(ROOT), str(scratch)], check=True)


if __name__ == "__main__":
    check(Path(sys.argv[1]))

