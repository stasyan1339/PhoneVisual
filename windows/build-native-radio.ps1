param(
    [string]$CMake = 'cmake',
    [string]$Ninja = 'ninja',
    [string]$Zig = 'zig',
    [Parameter(Mandatory)][string]$MipsPrefix,
    [string]$Xxd = 'xxd',
    [int]$Jobs = 2,
    [string]$OutputDirectory = (Join-Path $PSScriptRoot 'dist')
)
$ErrorActionPreference = 'Stop'
$zigPath = (Get-Command $Zig).Source.Replace('\', '/')
$build = Join-Path $PSScriptRoot 'obj/native-winusb-zig'
$source = Join-Path $PSScriptRoot 'native'
$mips = (Resolve-Path "${MipsPrefix}as.exe").Path.Replace('\', '/') -replace 'as\.exe$', ''
$configure = @(
    '-S', $source, '-B', $build, '-G', 'Ninja', "-DCMAKE_MAKE_PROGRAM=$((Get-Command $Ninja).Source)"
    "-DCMAKE_C_COMPILER=$zigPath;cc", "-DCMAKE_CXX_COMPILER=$zigPath;c++"
    "-DMIPS_AS=${mips}as.exe", "-DMIPS_LD=${mips}ld.exe", "-DMIPS_OBJCOPY=${mips}objcopy.exe"
    "-DXXD=$((Get-Command $Xxd).Source)", '-DCMAKE_BUILD_TYPE=Release'
)
& $CMake @configure
if ($LASTEXITCODE -ne 0) { throw 'Native receiver configure failed' }
& $CMake --build $build --target PhoneVisual.Radio --parallel $Jobs
if ($LASTEXITCODE -ne 0) { throw 'Native receiver build failed' }
New-Item -ItemType Directory -Force $OutputDirectory | Out-Null
Copy-Item (Join-Path $PSScriptRoot '../LICENSES/fpvDROID-notices.md') (Join-Path $OutputDirectory 'LICENSE-fpvDROID.md')
Copy-Item (Join-Path $PSScriptRoot '../LICENSES/libusb-LGPL-2.1.txt') (Join-Path $OutputDirectory 'LICENSE-libusb.txt')
Copy-Item (Join-Path $build 'PhoneVisual.Radio.exe') (Join-Path $OutputDirectory 'PhoneVisual.Radio.exe')
