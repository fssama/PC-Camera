param([ValidateSet('Install','Remove','Firewall')][string]$Mode = 'Install')

$ErrorActionPreference = 'Stop'
$rule = 'PC Camera Private LAN 49213'
$app = Join-Path $PSScriptRoot 'PC-Camera.exe'
$folder = Join-Path $env:ProgramFiles 'PC Camera'
$installed = Join-Path $folder 'PcCameraSource-1.2.dll'
$legacy = Join-Path $folder 'PcCameraSource.dll'
$registry = 'HKLM:\SOFTWARE\Classes\CLSID\{DF8B14D3-47F2-4630-8B9B-2CBCF3B5EE71}'
$admin = [Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()

if (!$admin.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    $arguments = '-NoProfile -ExecutionPolicy Bypass -File "' + $PSCommandPath + '" -Mode ' + $Mode
    try {
        $child = Start-Process -FilePath 'powershell.exe' -ArgumentList $arguments -Verb RunAs -PassThru -Wait -WindowStyle Hidden
        exit $child.ExitCode
    } catch { Write-Error $_; exit 1 }
}

function Set-LanRule {
    if (!(Test-Path -LiteralPath $app -PathType Leaf)) { throw 'PC-Camera.exe is missing.' }
    $existing = Get-NetFirewallRule -Name $rule -ErrorAction SilentlyContinue
    if ($existing) { $existing | Remove-NetFirewallRule }
    $ruleOptions = @{
        Name = $rule; DisplayName = 'PC Camera (private LAN)'; Direction = 'Inbound'; Action = 'Allow'
        Profile = 'Private'; Protocol = 'TCP'; LocalPort = 49213; RemoteAddress = 'LocalSubnet'; Program = $app
    }
    New-NetFirewallRule @ruleOptions | Out-Null
}

function Invoke-Registration([bool]$remove, [string]$component = $installed) {
    $argsLine = if ($remove) { '/s /u "' + $component + '"' } else { '/s "' + $component + '"' }
    $result = Start-Process -FilePath (Join-Path $env:windir 'System32\regsvr32.exe') -ArgumentList $argsLine -Wait -PassThru -WindowStyle Hidden
    if ($result.ExitCode) { throw "Component registration failed ($($result.ExitCode))." }
}

try {
    if ($Mode -eq 'Remove') {
        $server = Join-Path $registry 'InprocServer32'
        if (Test-Path -LiteralPath $server) {
            $registered = (Get-Item -LiteralPath $server).GetValue('')
            if ($registered -in @($installed, $legacy) -and (Test-Path -LiteralPath $registered)) {
                Invoke-Registration $true $registered
            }
        }
        foreach ($component in @($installed, $legacy)) {
            if (Test-Path -LiteralPath $component) { Remove-Item -LiteralPath $component }
        }
        if ((Test-Path -LiteralPath $folder) -and !(Get-ChildItem -LiteralPath $folder -Force)) {
            Remove-Item -LiteralPath $folder
        }
        $existing = Get-NetFirewallRule -Name $rule -ErrorAction SilentlyContinue
        if ($existing) { $existing | Remove-NetFirewallRule }
    }
    elseif ($Mode -eq 'Firewall') { Set-LanRule }
    else {
        if (![Environment]::Is64BitProcess -or [Environment]::OSVersion.Version.Build -lt 22000) {
            throw 'Windows 11 x64 is required for the system camera.'
        }
        $source = Join-Path $PSScriptRoot 'PcCameraSource.dll'
        if (!(Test-Path -LiteralPath $source -PathType Leaf)) { throw 'PcCameraSource.dll is missing.' }
        if (!(Test-Path -LiteralPath $app -PathType Leaf)) { throw 'PC-Camera.exe is missing.' }
        New-Item -ItemType Directory -Force $folder | Out-Null
        Copy-Item -LiteralPath $source -Destination $installed -Force
        Invoke-Registration $false
        Set-LanRule
    }
    exit 0
}
catch {
    $_ | Out-String | Set-Content -LiteralPath (Join-Path $env:TEMP 'PC-Camera-Setup.log') -Encoding utf8
    Write-Error $_
    exit 1
}
