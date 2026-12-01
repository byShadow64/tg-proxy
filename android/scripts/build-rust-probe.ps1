[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$NdkRoot,
    [string]$CargoPath = 'cargo.exe',
    [string]$BuildRoot,
    [switch]$Offline
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$android = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$manifest = Join-Path (Split-Path -Parent $android) 'rust/Cargo.toml'
$build = if ($BuildRoot) { [IO.Path]::GetFullPath($BuildRoot) } else { Join-Path $android 'app/build/rust-probe' }
$targetDir = Join-Path $build 'target'
$libraries = Join-Path $build 'jniLibs'
$toolchain = Join-Path (Resolve-Path -LiteralPath $NdkRoot).Path 'toolchains/llvm/prebuilt/windows-x86_64/bin'
$clang = Join-Path $toolchain 'clang.exe'
$ar = Join-Path $toolchain 'llvm-ar.exe'
$readElf = Join-Path $toolchain 'llvm-readelf.exe'
foreach ($binary in @($clang, $ar, $readElf)) {
    if (-not (Test-Path -LiteralPath $binary -PathType Leaf)) { throw 'Android NDK LLVM tools are unavailable.' }
}

$abis = @(
    @{ Rust = 'aarch64-linux-android'; Clang = 'aarch64-linux-android26'; Jni = 'arm64-v8a'; Machine = 'AArch64' },
    @{ Rust = 'x86_64-linux-android'; Clang = 'x86_64-linux-android26'; Jni = 'x86_64'; Machine = 'Advanced Micro Devices X86-64' }
)
foreach ($abi in $abis) {
    $target = $abi.Rust
    $suffix = $target.Replace('-', '_')
    $cargoPrefix = 'CARGO_TARGET_' + $suffix.ToUpperInvariant()
    $targetArg = '--target=' + $abi.Clang
    $variables = @{}
    $variables[$cargoPrefix + '_LINKER'] = $clang
    $variables[$cargoPrefix + '_RUSTFLAGS'] = '-Cstrip=symbols -Clink-arg=' + $targetArg
    $variables['CC_' + $suffix] = $clang
    $variables['AR_' + $suffix] = $ar
    $variables['CFLAGS_' + $suffix] = $targetArg
    $saved = @{}
    try {
        foreach ($name in $variables.Keys) {
            $saved[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
            [Environment]::SetEnvironmentVariable($name, $variables[$name], 'Process')
        }
        $arguments = @('build', '--locked', '--release', '--manifest-path', $manifest, '--target-dir', $targetDir, '--target', $target, '-p', 'tgproxy-android')
        if ($Offline) { $arguments += '--offline' }
        & $CargoPath @arguments
        if ($LASTEXITCODE -ne 0) { throw "Rust JNI build failed for $target." }
        $library = Join-Path $targetDir "$target/release/libtgproxy_android.so"
        $segments = @(& $readElf --wide --file-header --program-headers $library)
        if ($LASTEXITCODE -ne 0 -or !($segments -match ('^\s*Machine:\s+' + [regex]::Escape($abi.Machine) + '$'))) {
            throw "Rust JNI ELF architecture mismatch for $target."
        }
        $loads = @($segments | Where-Object { $_ -match '^\s+LOAD\s+' })
        $underAligned = $loads | Where-Object {
            $alignment = ($_.Trim() -split '\s+')[-1]
            [Convert]::ToUInt64($alignment, 16) -lt 16384
        }
        if ($loads.Count -eq 0 -or $underAligned) {
            throw "Rust JNI library is not 16 KiB page aligned for $target. Use Android NDK r28 or newer."
        }
        $destination = Join-Path $libraries $abi.Jni
        New-Item -ItemType Directory -Force -Path $destination | Out-Null
        Copy-Item -LiteralPath $library -Destination $destination
    } finally {
        foreach ($name in $saved.Keys) { [Environment]::SetEnvironmentVariable($name, $saved[$name], 'Process') }
    }
}

if (!$BuildRoot) {
    Write-Host "Use -Ptgproxy.rustProbeJniDir=$libraries to package the JNI libraries in the debug test APK."
    Write-Host "Use -Ptgproxy.rustRuntimeJniDir=$libraries to build the isolated Rust debug app."
}
