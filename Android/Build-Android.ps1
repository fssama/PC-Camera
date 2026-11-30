param(
    [Parameter(Mandatory)][string]$PlatformJar,
    [Parameter(Mandatory)][string]$BuildTools,
    [Parameter(Mandatory)][string]$Output,
    [Parameter(Mandatory)][string]$Keystore
)

$ErrorActionPreference = 'Stop'
$PlatformJar = (Resolve-Path -LiteralPath $PlatformJar).Path
$BuildTools = (Resolve-Path -LiteralPath $BuildTools).Path
$Output = [IO.Path]::GetFullPath($Output)
$Keystore = [IO.Path]::GetFullPath($Keystore)
if (!$env:PC_CAMERA_SIGNING_PASSWORD) { throw 'Set PC_CAMERA_SIGNING_PASSWORD before building.' }

function Invoke-BuildTool([string]$File, [string[]]$Arguments) {
    & $File @Arguments
    if ($LASTEXITCODE) { throw "Build step failed: $File ($LASTEXITCODE)" }
}

$stage = Join-Path ([IO.Path]::GetDirectoryName($Output)) '.apk-build'
$classes = Join-Path $stage 'classes'
$unsigned = Join-Path $stage 'unsigned.apk'
$unaligned = Join-Path $stage 'unaligned.apk'
$aligned = Join-Path $stage 'aligned.apk'
New-Item -ItemType Directory -Force $stage, $classes, ([IO.Path]::GetDirectoryName($Keystore)) | Out-Null
Push-Location $stage
try {
    $sources = @(Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'src') -Recurse -Filter '*.java').FullName
    Invoke-BuildTool 'javac' (@('-encoding','UTF-8','--release','8','-g:none','-classpath',$PlatformJar,'-d',$classes) + $sources)
    Invoke-BuildTool 'jar' @('cf', 'app.jar', '-C', $classes, '.')
    Invoke-BuildTool 'java' @('-cp',(Join-Path $BuildTools 'lib/d8.jar'),'com.android.tools.r8.D8',
        '--release','--min-api','24','--lib',$PlatformJar,'--output',$stage,(Join-Path $stage 'app.jar'))
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'res') -Destination . -Recurse -Force
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'AndroidManifest.xml') -Destination . -Force
    Copy-Item -LiteralPath $PlatformJar -Destination 'platform.jar' -Force
    Invoke-BuildTool (Join-Path $BuildTools 'aapt2.exe') @('compile','--dir','res','-o','res.zip')
    Invoke-BuildTool (Join-Path $BuildTools 'aapt2.exe') @('link','-I','platform.jar','--manifest',
        'AndroidManifest.xml','--version-code','2','--version-name','1.2.0','-o','unsigned.apk','res.zip')
    Copy-Item -LiteralPath $unsigned -Destination $unaligned -Force
    Invoke-BuildTool 'jar' @('uf', $unaligned, 'classes.dex')
    Invoke-BuildTool (Join-Path $BuildTools 'zipalign.exe') @('-f','4','unaligned.apk','aligned.apk')
    if (!(Test-Path -LiteralPath $Keystore)) {
        Invoke-BuildTool 'keytool' @('-genkeypair','-keystore',$Keystore,'-storetype','PKCS12',
            '-storepass:env','PC_CAMERA_SIGNING_PASSWORD','-alias','pc-camera','-keyalg','RSA','-keysize','3072',
            '-validity','3650','-dname','CN=PC Camera Local')
    }
    Invoke-BuildTool 'java' @('-jar',(Join-Path $BuildTools 'lib/apksigner.jar'),'sign','--ks',$Keystore,
        '--ks-pass','env:PC_CAMERA_SIGNING_PASSWORD','--ks-key-alias','pc-camera','--out',$Output,$aligned)
}
finally { Pop-Location }
