param(
    [Parameter(Mandatory)][string]$Compiler,
    [Parameter(Mandatory)][string]$SdkHeaders,
    [Parameter(Mandatory)][string]$SdkLibPackage,
    [Parameter(Mandatory)][string]$WilHeaders,
    [Parameter(Mandatory)][string]$Output
)

$ErrorActionPreference = 'Stop'
$Compiler = (Resolve-Path -LiteralPath $Compiler).Path
$SdkHeaders = (Resolve-Path -LiteralPath $SdkHeaders).Path
$SdkLibPackage = (Resolve-Path -LiteralPath $SdkLibPackage).Path
$WilHeaders = (Resolve-Path -LiteralPath $WilHeaders).Path
$Output = [IO.Path]::GetFullPath($Output)
$outParent = [IO.Path]::GetDirectoryName($Output)
$objects = Join-Path $outParent '.native-objects'
New-Item -ItemType Directory -Force $objects | Out-Null

$compilerRoot = [IO.Path]::GetFullPath((Join-Path ([IO.Path]::GetDirectoryName($Compiler)) '../../..'))
$env:INCLUDE = (@((Join-Path $compilerRoot 'include'), $WilHeaders) +
    @('ucrt','shared','um','winrt','cppwinrt' | ForEach-Object { Join-Path $SdkHeaders $_ })) -join ';'
$env:LIB = @((Join-Path $compilerRoot 'lib/x64'),
    (Join-Path $SdkLibPackage 'um/x64'), (Join-Path $SdkLibPackage 'ucrt/x64')) -join ';'
$env:Path = [IO.Path]::GetDirectoryName($Compiler) + ';' + $env:Path
$files = @(Get-ChildItem -LiteralPath $PSScriptRoot -Filter '*.cpp').FullName
$exports = Join-Path $PSScriptRoot 'VCamSampleSource.def'
$options = @('/nologo','/LD','/MT','/O2','/EHsc','/std:c++20','/utf-8','/DUNICODE','/D_UNICODE','/DNDEBUG','/DNOMINMAX')
$link = @('/link',"/DEF:$exports","/OUT:$Output",'/IMPLIB:PcCameraSource.lib',
    'mfsensorgroup.lib','mf.lib','mfplat.lib','mfuuid.lib','mfreadwrite.lib','ole32.lib','oleaut32.lib',
    'propsys.lib','strmiids.lib','runtimeobject.lib','advapi32.lib','user32.lib','shlwapi.lib',
    'uuid.lib','windowscodecs.lib')
Push-Location $objects
try {
    & $Compiler @options @files @link
    if ($LASTEXITCODE) { throw "Native build failed ($LASTEXITCODE)." }
}
finally { Pop-Location }
