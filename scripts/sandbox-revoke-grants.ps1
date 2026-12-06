<#
.SYNOPSIS
    回收 P2-6 给工具链目录打的 AppContainer 包 SID 授权。

.DESCRIPTION
    含包 SID ACE 的目录对普通 Low IL 进程表现为「拒绝访问」（见 docs/SANDBOX_PLAN.md §4.2
    的 P2-7 实验结论），会导致改用受限令牌 + Low IL 后 Maven 仓库、JDK 读不到。
    脚本按 profile 名推导包 SID，只删这一个 SID 的 ACE，不碰其它授权。

    默认只打印计划，加 -Apply 才真正执行。

.EXAMPLE
    powershell -File scripts\sandbox-revoke-grants.ps1
    powershell -File scripts\sandbox-revoke-grants.ps1 -Apply
#>
param(
    [string]$ProfileName = "JinyueCommandSandbox",
    [string[]]$Roots,
    [switch]$Apply
)

$ErrorActionPreference = "Stop"

Add-Type -Namespace SandboxAcl -Name NativeMethods -MemberDefinition @'
[DllImport("userenv.dll", CharSet = CharSet.Unicode)]
public static extern int DeriveAppContainerSidFromAppContainerName(string name, out IntPtr sid);

[DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
[return: MarshalAs(UnmanagedType.Bool)]
public static extern bool ConvertSidToStringSidW(IntPtr sid, out IntPtr str);

[DllImport("kernel32.dll")]
public static extern IntPtr LocalFree(IntPtr h);
'@

function Get-ContainerSid([string]$name) {
    $sidPtr = [IntPtr]::Zero
    $hr = [SandboxAcl.NativeMethods]::DeriveAppContainerSidFromAppContainerName($name, [ref]$sidPtr)
    if ($hr -ne 0 -or $sidPtr -eq [IntPtr]::Zero) {
        throw ("DeriveAppContainerSidFromAppContainerName 失败 hr=0x{0:X8}" -f $hr)
    }
    try {
        $strPtr = [IntPtr]::Zero
        if (-not [SandboxAcl.NativeMethods]::ConvertSidToStringSidW($sidPtr, [ref]$strPtr)) {
            throw "ConvertSidToStringSid 失败"
        }
        try {
            return [Runtime.InteropServices.Marshal]::PtrToStringUni($strPtr)
        } finally {
            [void][SandboxAcl.NativeMethods]::LocalFree($strPtr)
        }
    } finally {
        [void][SandboxAcl.NativeMethods]::LocalFree($sidPtr)
    }
}

function Test-HasSid([string]$path, [string]$sid) {
    $acl = (icacls $path 2>&1 | Out-String)
    return $acl.Contains($sid)
}

if (-not $Roots) {
    $candidates = @(
        $env:JAVA_HOME,
        (Join-Path $env:USERPROFILE ".m2\repository"),
        (Join-Path $env:USERPROFILE ".m2\settings.xml"),
        (Join-Path $env:APPDATA "npm"),
        (Join-Path $env:LOCALAPPDATA "npm-cache"),
        (Join-Path $env:TEMP "jinyue-sandbox-temp"),
        (Get-Location).Path
    )
    $mvn = Get-Command mvn.cmd -ErrorAction SilentlyContinue
    if ($mvn) {
        $candidates += (Split-Path (Split-Path $mvn.Source -Parent) -Parent)
    }
    $Roots = $candidates | Where-Object { $_ -and (Test-Path $_) } | Select-Object -Unique
}

$sid = Get-ContainerSid $ProfileName
Write-Host "profile = $ProfileName"
Write-Host "sid     = $sid"
Write-Host "mode    = $(if ($Apply) { 'apply' } else { 'plan' })"

$hit = 0
$failed = 0
foreach ($root in $Roots) {
    if (-not (Test-Path $root)) {
        Write-Host "[skip] $root（不存在）"
        continue
    }
    if (-not (Test-HasSid $root $sid)) {
        Write-Host "[skip] $root（无包 SID）"
        continue
    }
    $hit++
    if (-not $Apply) {
        Write-Host "[plan] $root"
        continue
    }
    & icacls $root /remove ("*" + $sid) /C /Q | Out-Null
    if (Test-HasSid $root $sid) {
        Write-Host "[fail] $root（ACE 仍存在，可能不是当前用户所有）"
        $failed++
    } else {
        Write-Host "[done] $root"
    }
}

Write-Host "命中 $hit 个目录，失败 $failed 个"
if (-not $Apply -and $hit -gt 0) {
    Write-Host "加 -Apply 执行删除"
}
if ($failed -gt 0) {
    exit 1
}
