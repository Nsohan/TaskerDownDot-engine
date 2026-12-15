# Build downdot-engine.jar (Android DEX) on Windows using Gradle + d8.
$ErrorActionPreference = 'Stop'

$HERE = Split-Path -Parent $MyInvocation.MyCommand.Path
$SDK = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }

$ANDROID_PLATFORM = if ($env:ANDROID_PLATFORM) { $env:ANDROID_PLATFORM } else { '36' }
$BUILD_TOOLS = if ($env:BUILD_TOOLS) { $env:BUILD_TOOLS } else { '35.0.0' }

$ANDROID_JAR = Join-Path $SDK "platforms\android-$ANDROID_PLATFORM\android.jar"
$D8 = Join-Path $SDK "build-tools\$BUILD_TOOLS\d8.bat"

if (-not (Test-Path $ANDROID_JAR)) { throw "Missing $ANDROID_JAR" }
if (-not (Test-Path $D8)) { throw "Missing $D8" }

Push-Location $HERE
try {
    Write-Host "Building Kotlin jar and collecting dependencies..."
    & .\gradlew.bat jar collectDeps --no-daemon
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    $appJar = Join-Path $HERE 'build\libs\downdot-engine-1.0.0.jar'
    $depsDir = Join-Path $HERE 'build\deps'
    $outJar = Join-Path $HERE 'build\downdot-engine.jar'

    if (Test-Path $outJar) { Remove-Item -Force $outJar }

    $inputJars = @($appJar) + @(Get-ChildItem $depsDir -Filter '*.jar' | ForEach-Object { $_.FullName })
    $inputsFile = Join-Path $HERE 'build\d8-inputs.txt'
    $inputJars | Set-Content -Path $inputsFile -Encoding ascii

    Write-Host "Dexing $($inputJars.Count) jars with build-tools $BUILD_TOOLS..."
    & $D8 --lib $ANDROID_JAR --min-api 31 --output $outJar "@$inputsFile"
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    # d8 strips non-class resources; copy required OkHttp & Rhino resources into a temp dir and add via jar.exe uf.
    $resDir = Join-Path $HERE 'build\res-tmp'
    if (Test-Path $resDir) { Remove-Item -Recurse -Force $resDir }
    New-Item -ItemType Directory -Force -Path $resDir | Out-Null

    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    foreach ($depJar in Get-ChildItem $depsDir -Filter '*.jar') {
        $depZip = [System.IO.Compression.ZipFile]::OpenRead($depJar.FullName)
        try {
            foreach ($entry in $depZip.Entries) {
                if ($entry.Name -ne '' -and ($entry.FullName -like 'okhttp3/internal/publicsuffix/*' -or
                    $entry.FullName -like 'org/mozilla/javascript/resources/*')) {
                    $destPath = Join-Path $resDir ($entry.FullName -replace '/', '\')
                    $destParent = Split-Path -Parent $destPath
                    if (-not (Test-Path $destParent)) { New-Item -ItemType Directory -Force -Path $destParent | Out-Null }
                    $inStream = $entry.Open()
                    $outStream = [System.IO.File]::Create($destPath)
                    try { $inStream.CopyTo($outStream) } finally {
                        $inStream.Dispose()
                        $outStream.Dispose()
                    }
                }
            }
        } finally {
            $depZip.Dispose()
        }
    }

    $jarExe = Join-Path (Split-Path -Parent (Get-Command javac).Source) 'jar.exe'
    & $jarExe uf $outJar -C $resDir .
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    $size = (Get-Item $outJar).Length
    $mb = [math]::Round($size / 1MB, 2)
    Write-Host "Built $outJar ($size bytes / $mb MB)"
} finally {
    Pop-Location
}
