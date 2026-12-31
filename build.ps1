param([string]$Game = '', [string]$VersionDir = '')
$ErrorActionPreference = 'Stop'

$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$localPaths = Join-Path $Root 'local.paths.ps1'
if (Test-Path -LiteralPath $localPaths) {
    . $localPaths
}
if ([string]::IsNullOrWhiteSpace($Game)) { $Game = $env:MC_GAME_DIR }
if ([string]::IsNullOrWhiteSpace($VersionDir)) { $VersionDir = $env:MC_VERSION_DIR }
if ([string]::IsNullOrWhiteSpace($Game) -or [string]::IsNullOrWhiteSpace($VersionDir)) {
    throw "Missing local Minecraft paths. Create a gitignored local.paths.ps1 or pass -Game <mcDir> -VersionDir <versionDir> (or set MC_GAME_DIR / MC_VERSION_DIR)."
}
$Lib  = Join-Path $Game 'libraries'
$Mods = Join-Path $VersionDir 'mods'

$cp = @(
    "$Lib\net\minecraftforge\mergetool\1.1.5\mergetool-1.1.5-api.jar",
    "$Lib\net\minecraftforge\eventbus\6.0.5\eventbus-6.0.5.jar",
    "$Lib\net\minecraftforge\forgespi\7.0.1\forgespi-7.0.1.jar",
    "$Lib\org\apache\maven\maven-artifact\3.8.5\maven-artifact-3.8.5.jar",
    "$Lib\net\minecraftforge\forge\1.20.1-47.4.11\forge-1.20.1-47.4.11-client.jar",
    "$Lib\net\minecraft\client\1.20.1-20230612.114412\client-1.20.1-20230612.114412-srg.jar",
    "$Lib\net\minecraftforge\forge\1.20.1-47.4.11\forge-1.20.1-47.4.11-universal.jar",
    "$Lib\net\minecraftforge\fmlcore\1.20.1-47.4.11\fmlcore-1.20.1-47.4.11.jar",
    "$Lib\net\minecraftforge\fmlloader\1.20.1-47.4.11\fmlloader-1.20.1-47.4.11.jar",
    "$Lib\net\minecraftforge\javafmllanguage\1.20.1-47.4.11\javafmllanguage-1.20.1-47.4.11.jar",
    "$Lib\org\spongepowered\mixin\0.8.5\mixin-0.8.5.jar",
    "$Lib\org\apache\logging\log4j\log4j-api\2.19.0\log4j-api-2.19.0.jar",
    "$Lib\com\electronwill\night-config\core\3.6.4\core-3.6.4.jar",
    "$Lib\com\electronwill\night-config\toml\3.6.4\toml-3.6.4.jar",
    "$Lib\org\joml\joml\1.10.5\joml-1.10.5.jar",
    "$Lib\org\lwjgl\lwjgl\3.3.1\lwjgl-3.3.1.jar",
    "$Lib\org\lwjgl\lwjgl-opengl\3.3.1\lwjgl-opengl-3.3.1.jar",
    "$Lib\org\ow2\asm\asm\9.8\asm-9.8.jar",
    "$Lib\org\ow2\asm\asm-tree\9.8\asm-tree-9.8.jar",
    "$Lib\com\mojang\brigadier\1.1.8\brigadier-1.1.8.jar",
    "$Lib\com\mojang\datafixerupper\6.0.8\datafixerupper-6.0.8.jar",
    "$Lib\com\google\guava\guava\25.1-jre\guava-25.1-jre.jar",
    "$Mods\embeddium-0.3.31+mc1.20.1.jar"
) -join ';'

$Build   = Join-Path $Root 'build'
$out=Join-Path $Build ([guid]::NewGuid().ToString())
$classes=Join-Path $out classes
New-Item -ItemType Directory -Path $classes -Force | Out-Null
$math="$Lib\org\joml\joml\1.10.5\joml-1.10.5.jar"
$asm="$Lib\org\ow2\asm\asm\9.8\asm-9.8.jar;$Lib\org\ow2\asm\asm-tree\9.8\asm-tree-9.8.jar"
$core=(Get-ChildItem "$Root\src\tangyuan\core" -Filter *.java).FullName
javac --release 17 -encoding UTF-8 -proc:none -cp $math -d $classes $core
if ($LASTEXITCODE) {throw 'Core compile failed'}
$rest=(Get-ChildItem "$Root\src" -Recurse -Filter *.java | Where-Object DirectoryName -ne "$Root\src\tangyuan\core").FullName
javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$cp" -d $classes $rest
if ($LASTEXITCODE) {throw 'Client compile failed'}

javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$math" -d $out "$Root\test\Checks.java"
if ($LASTEXITCODE) {throw 'Test compile failed'}
java -ea -cp "$out;$classes;$math" tangyuan.core.Checks
if ($LASTEXITCODE) {throw 'Tests failed'}

$lwjglStandalone = "$Lib\org\lwjgl\lwjgl\3.3.1\lwjgl-3.3.1.jar"
$lwjglNativesStandalone = "$Lib\org\lwjgl\lwjgl\3.3.1\lwjgl-3.3.1-natives-windows.jar"
javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$lwjglStandalone" -d $out "$Root\test\StandaloneSafetyValveCheck.java"
if ($LASTEXITCODE) {throw 'StandaloneSafetyValveCheck compile failed'}
java -ea -cp "$out;$classes;$lwjglStandalone;$lwjglNativesStandalone" tangyuan.gl.StandaloneSafetyValveCheck
if ($LASTEXITCODE) {throw 'StandaloneSafetyValveCheck failed'}

# Verify pure-Java vanilla/profile helpers compile cleanly with zero MC/LWJGL dependency
$pureOut = Join-Path $out 'pure'
New-Item -ItemType Directory -Path $pureOut -Force | Out-Null
javac --release 17 -encoding UTF-8 -proc:none -d $pureOut `
    "$Root\src\tangyuan\vanilla\QuadMath.java" `
    "$Root\src\tangyuan\vanilla\SeenPartStack.java" `
    "$Root\src\tangyuan\vanilla\VanillaColdCache.java" `
    "$Root\src\tangyuan\profile\TimingStack.java" `
    "$Root\test\PureHelpersCheck.java"
if ($LASTEXITCODE) {throw 'PureHelpersCheck compile failed'}
java -ea -cp $pureOut tangyuan.PureHelpersCheck
if ($LASTEXITCODE) {throw 'PureHelpersCheck failed'}

$moonCandidates = @()
foreach ($moonDir in @("$Root\..\Mooncake\build", $Mods)) {
    if (Test-Path -LiteralPath $moonDir) {
        $moonCandidates += Get-ChildItem -LiteralPath $moonDir -Filter 'mooncake-*.jar' -File -ErrorAction SilentlyContinue
    }
}
$moonItem = $moonCandidates | Sort-Object Name -Descending | Select-Object -First 1
$moon = if ($moonItem) { $moonItem.FullName } else { $null }
if($moon -and (Test-Path -LiteralPath $moon)){
    Write-Host "[Build] Using Mooncake: $moon"
    javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$moon" -d $out "$Root\test\MetricsCheck.java"
    if ($LASTEXITCODE) {throw 'Metrics test compile failed'}
    java -ea -cp "$out;$classes;$moon" mooncake.MetricsCheck $out
    if ($LASTEXITCODE) {throw 'Metrics test failed'}
}

$sessionCp = "$out;$classes;$cp;$Lib\it\unimi\dsi\fastutil\8.5.9\fastutil-8.5.9.jar;$Lib\org\lwjgl\lwjgl\3.3.1\lwjgl-3.3.1-natives-windows.jar;$Lib\com\mojang\logging\1.1.1\logging-1.1.1.jar;$Lib\com\mojang\authlib\4.0.43\authlib-4.0.43.jar;$Lib\org\slf4j\slf4j-api\2.0.1\slf4j-api-2.0.1.jar;$Lib\org\apache\logging\log4j\log4j-core\2.19.0\log4j-core-2.19.0.jar;$Lib\com\google\guava\guava\25.1-jre\guava-25.1-jre.jar;$Lib\com\google\code\gson\gson\2.10\gson-2.10.jar"
javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$cp" -d $out "$Root\test\HiZMathCheck.java"
if ($LASTEXITCODE) {throw 'HiZMathCheck compile failed'}
java -ea -cp $sessionCp tangyuan.gl.HiZMathCheck
if ($LASTEXITCODE) {throw 'HiZMathCheck failed'}

javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$cp" -d $out "$Root\test\HiZVisibilityCheck.java"
if ($LASTEXITCODE) {throw 'HiZVisibilityCheck compile failed'}
java -ea -cp $sessionCp tangyuan.gl.HiZVisibilityCheck
if ($LASTEXITCODE) {throw 'HiZVisibilityCheck failed'}

javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$cp" -d $out "$Root\test\ArmorStandSnapshotMathCheck.java"
if ($LASTEXITCODE) {throw 'ArmorStandSnapshotMathCheck compile failed'}
java -ea -cp $sessionCp tangyuan.vanilla.ArmorStandSnapshotMathCheck
if ($LASTEXITCODE) {throw 'ArmorStandSnapshotMathCheck failed'}

javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$cp" -d $out "$Root\test\ParticleMathCheck.java"
if ($LASTEXITCODE) {throw 'ParticleMathCheck compile failed'}
java -ea -cp $sessionCp tangyuan.gl.ParticleMathCheck
if ($LASTEXITCODE) {throw 'ParticleMathCheck failed'}

javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$cp" -d $out "$Root\test\ShaderPrepCheck.java"
if ($LASTEXITCODE) {throw 'ShaderPrepCheck compile failed'}
java -ea -cp $sessionCp tangyuan.gl.ShaderPrepCheck
if ($LASTEXITCODE) {throw 'ShaderPrepCheck failed'}

javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$cp" -d $out "$Root\test\IrisShaderCheck.java"
if ($LASTEXITCODE) {throw 'IrisShaderCheck compile failed'}
java -ea -cp $sessionCp tangyuan.gl.IrisShaderCheck
if ($LASTEXITCODE) {throw 'IrisShaderCheck failed'}

javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$cp" -d $out "$Root\test\OverlayFilterCheck.java"
if ($LASTEXITCODE) {throw 'OverlayFilterCheck compile failed'}
java -ea -cp $sessionCp tangyuan.hud.OverlayFilterCheck
if ($LASTEXITCODE) {throw 'OverlayFilterCheck failed'}

javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$cp" -d $out "$Root\test\SessionLifecycleCheck.java"
if ($LASTEXITCODE) {throw 'SessionLifecycleCheck compile failed'}
java -ea -cp $sessionCp tangyuan.world.SessionLifecycleCheck $out
if ($LASTEXITCODE) {throw 'SessionLifecycleCheck failed'}

$embeddiumTestCp = "$sessionCp;$Lib\org\apache\commons\commons-lang3\3.12.0\commons-lang3-3.12.0.jar"
javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$cp;$Lib\com\google\code\gson\gson\2.10\gson-2.10.jar" -d $out "$Root\test\EmbeddiumSettingsCheck.java"
if ($LASTEXITCODE) {throw 'EmbeddiumSettingsCheck compile failed'}
java -ea -cp $embeddiumTestCp tangyuan.gui.EmbeddiumSettingsCheck $Root
if ($LASTEXITCODE) {throw 'EmbeddiumSettingsCheck failed'}

javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$cp" -d $out "$Root\test\GlFallbackCheck.java"
if ($LASTEXITCODE) {throw 'GlFallbackCheck compile failed'}
java -ea -cp $sessionCp tangyuan.gl.GlFallbackCheck
if ($LASTEXITCODE) {throw 'GlFallbackCheck failed'}

$verifyJars = @(
    "$Lib\net\minecraftforge\forge\1.20.1-47.4.11\forge-1.20.1-47.4.11-client.jar",
    "$Lib\net\minecraft\client\1.20.1-20230612.114412\client-1.20.1-20230612.114412-srg.jar",
    "$Lib\net\minecraftforge\forge\1.20.1-47.4.11\forge-1.20.1-47.4.11-universal.jar",
    "$Mods\embeddium-0.3.31+mc1.20.1.jar",
    "$Mods\create-1.20.1-6.0.8.jar",
    "$Mods\copycats-3.0.10+mc.1.20.1-forge.jar",
    "$Mods\oculus-mc1.20.1-1.8.0.jar"
)
if ($moon -and (Test-Path -LiteralPath $moon)) {
    $verifyJars += $moon
}
javac --release 17 -encoding UTF-8 -proc:none -cp "$asm" -d $out "$Root\test\MixinVerifyCheck.java"
if ($LASTEXITCODE) {throw 'MixinVerifyCheck compile failed'}
java -ea -cp "$out;$asm" tangyuan.verify.MixinVerifyCheck "$Root\resources\tangyuan.mixins.json" $classes @verifyJars
if ($LASTEXITCODE) {throw 'MixinVerifyCheck failed'}

$preReleaseCp = "$out;$classes;$cp;$asm;$Lib\com\google\code\gson\gson\2.10\gson-2.10.jar;$Lib\org\apache\commons\commons-lang3\3.12.0\commons-lang3-3.12.0.jar;$Lib\com\google\guava\guava\25.1-jre\guava-25.1-jre.jar;$Lib\it\unimi\dsi\fastutil\8.5.9\fastutil-8.5.9.jar"
javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$cp;$asm;$Lib\com\google\code\gson\gson\2.10\gson-2.10.jar" -d $out "$Root\test\PreReleaseCheck.java"
if ($LASTEXITCODE) {throw 'PreReleaseCheck compile failed'}
java -ea -cp $preReleaseCp tangyuan.verify.PreReleaseCheck $classes "$Root\resources\tangyuan.mixins.json"
if ($LASTEXITCODE) {throw 'PreReleaseCheck failed'}

$fangtang="$Root\..\Fangtang\build\fangtang-0.3.3.jar"
if(!(Test-Path -LiteralPath $fangtang)){
    $latestFt = Get-ChildItem "$Root\..\Fangtang\build" -Filter 'fangtang-*.jar' -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
    if($latestFt){$fangtang=$latestFt.FullName}
}
if(Test-Path -LiteralPath $fangtang){
    Write-Host "[Build] Using Fangtang: $fangtang"
    javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$math;$fangtang" -d $out "$Root\test\TangyuanColdIntegration.java"
    if ($LASTEXITCODE) {throw 'TangyuanColdIntegration compile failed'}
    java -ea -cp "$out;$classes;$math;$fangtang" fangtang.core.TangyuanColdIntegration
    if ($LASTEXITCODE) {throw 'TangyuanColdIntegration failed'}

    $lwjgl = "$Lib\org\lwjgl\lwjgl\3.3.1\lwjgl-3.3.1.jar"
    $lwjglNatives = "$Lib\org\lwjgl\lwjgl\3.3.1\lwjgl-3.3.1-natives-windows.jar"
    javac --release 17 -encoding UTF-8 -proc:none -cp "$classes;$math;$lwjgl;$fangtang" -d $out "$Root\test\TangyuanArenaIntegration.java"
    if ($LASTEXITCODE) {throw 'TangyuanArenaIntegration compile failed'}
    java -ea -cp "$out;$classes;$math;$lwjgl;$lwjglNatives;$fangtang" fangtang.core.TangyuanArenaIntegration
    if ($LASTEXITCODE) {throw 'TangyuanArenaIntegration failed'}
}

$jar=Join-Path $Build 'tangyuan-0.28.2.jar'
jar cfm $jar "$Root\manifest.mf" -C $classes . -C "$Root\resources" .
if ($LASTEXITCODE) {throw 'Packaging failed'}

# Jar cleanliness check: 0 test classes, pack.mcmeta, icon.png, and lang files must be present
$jarEntries = jar tf $jar
if ($LASTEXITCODE) {throw 'jar tf failed'}
$testEntries = @($jarEntries | Where-Object {
    $_ -match '(Check|Integration|BinaryProbe)\.class$' -and
    $_ -ne 'tangyuan/gui/EmbeddiumSettingsIntegration.class'
})
if ($testEntries.Count -ne 0) {
    throw "Jar contains unexpected test classes: $($testEntries -join ', ')"
}
if (-not ($jarEntries -contains 'pack.mcmeta')) {
    throw 'Jar is missing pack.mcmeta'
}
if (-not ($jarEntries -contains 'icon.png')) {
    throw 'Jar is missing icon.png'
}
Add-Type -AssemblyName System.Drawing
$iconStream = $null
$iconZip = $null
try {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $iconZip = [System.IO.Compression.ZipFile]::OpenRead($jar)
    $iconEntry = $iconZip.GetEntry('icon.png')
    $iconStream = $iconEntry.Open()
    $iconImg = [System.Drawing.Image]::FromStream($iconStream)
    try {
        if ($iconImg.Width -ne 240 -or $iconImg.Height -ne 240) {
            throw "icon.png dimensions must be 240x240 for Catalogue compatibility, got $($iconImg.Width)x$($iconImg.Height)"
        }
    } finally {
        $iconImg.Dispose()
    }
} finally {
    if ($iconStream) { $iconStream.Dispose() }
    if ($iconZip) { $iconZip.Dispose() }
}
foreach ($lang in @('assets/tangyuan/lang/zh_cn.json', 'assets/tangyuan/lang/en_us.json')) {
    if (-not ($jarEntries -contains $lang)) {
        throw "Jar is missing lang file: $lang"
    }
}
foreach ($lic in @('META-INF/LICENSE', 'META-INF/LICENSE-API-MIT')) {
    if (-not ($jarEntries -contains $lic)) {
        throw "Jar is missing license file: $lic"
    }
}
Write-Host "[Build] Jar cleanliness OK: 0 test classes, pack.mcmeta, icon.png, lang & license files present ($($jarEntries.Count) entries)"

Get-Item $jar | Select-Object FullName, Length
Get-FileHash $jar
