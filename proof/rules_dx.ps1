# Runs the PowerShell and Julia quality actions of rules_dx with Bazel before and after the change,
# and prints how much each build wrote to the disk with the output root. Only these actions run
# again: the first build puts everything else into a disk cache.
param([string]$Before, [string]$After)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false

@"
startup:windows --output_user_root=D:/bz
startup:windows --nowindows_enable_symlinks
common --disk_cache=D:/disk-cache
common --repository_cache=
common --repo_contents_cache=D:/dx-repo-contents
common --noexperimental_check_external_repository_files
"@ | Add-Content user.bazelrc
$powershell = '//powershell/private/quality:powershell.bzl'
$arguments = @(
    'build', '--keep_going', '--noshow_progress',
    "--aspects=$powershell%real_powershell_lint_aspect,$powershell%real_powershell_format_aspect,//julia/private/quality:julia.bzl%real_julia_lint_aspect",
    '--output_groups=dx_results',
    '--modify_execution_info=Dx.*Quality.*=+no-cache',
    '//powershell/tests/analyzer/...', '//powershell/tests/conformance/...', '//julia/tests/fixtures/...'
)

function Get-WrittenBytes {
    Write-VolumeCache -DriveLetter D
    (Get-CimInstance Win32_PerfRawData_PerfDisk_LogicalDisk -Filter "Name='D:'").DiskWriteBytesPersec
}

New-Item -ItemType Directory -Force D:/profiles | Out-Null
$failed = $false
$rows = @('| build | exit code | seconds | GB written to D: | GB free before | peak GB used | processes |', '|---|---|---|---|---|---|---|')
foreach ($name in 'fill', 'before', 'after', 'before', 'after') {
    $bazel = if ($name -eq 'after') { $After } else { $Before }
    & $bazel clean
    $start = Get-WrittenBytes
    # The sandboxes are gone after the build, so look at the free space while it runs.
    $free = ([IO.DriveInfo]'D').AvailableFreeSpace
    $disk = [hashtable]::Synchronized(@{ Least = $free; Stop = $false })
    $sampler = Start-ThreadJob {
        $disk = $using:disk
        while (-not $disk.Stop) {
            $disk.Least = [math]::Min($disk.Least, ([IO.DriveInfo]'D').AvailableFreeSpace)
            Start-Sleep -Milliseconds 500
        }
    }
    $watch = [Diagnostics.Stopwatch]::StartNew()
    & $bazel @arguments "--profile=D:/profiles/$($rows.Count)-$name.gz" 2>&1 | ForEach-Object { "$_" } | Tee-Object build.log
    $code = $LASTEXITCODE
    $seconds = [int]$watch.Elapsed.TotalSeconds
    $gb = [math]::Round(((Get-WrittenBytes) - $start) / 1e9, 2)
    $disk.Stop = $true
    Receive-Job $sampler -Wait -AutoRemoveJob
    $peak = [math]::Round(($free - $disk.Least) / 1e9, 2)
    $processes = Select-String -Path build.log -Pattern 'processes?: .*' | Select-Object -Last 1 | ForEach-Object { $_.Matches[0].Value }
    if ($code -ne 0 -or $processes -notmatch 'worker') { $failed = $true }
    $rows += "| $name | $code | $seconds | $gb | $([math]::Round($free / 1e9, 2)) | $peak | $processes |"
    & $bazel shutdown
}
$rows | Tee-Object -FilePath $env:GITHUB_STEP_SUMMARY -Append
# The change looks up each input of a worker request twice more, about 1000 in these actions.
& "$env:JAVA_HOME_21_X64\bin\java.exe" "$PSScriptRoot\StatCost.java" D:/dx-repo-contents 1000 |
    Tee-Object -FilePath $env:GITHUB_STEP_SUMMARY -Append
if ($LASTEXITCODE -ne 0) { $failed = $true }
if ($failed) { throw 'a build failed or ran no worker' }
