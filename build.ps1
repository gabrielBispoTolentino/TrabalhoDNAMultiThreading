# Gera dist/TrabalhoDNA.jar (equivalente ao build.sh).
# MPJ so e incluido se MPJ_HOME apontar para o MPJ Express.
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
$sep = [IO.Path]::PathSeparator

function Check($name) { if ($LASTEXITCODE -ne 0) { throw "$name falhou" } }

$mpj = $env:MPJ_HOME -and (Test-Path "$env:MPJ_HOME/lib/mpj.jar")
$jocl = (Resolve-Path "lib/jocl-2.0.5.jar").Path

# usa o jar do PATH; se nao estiver la, procura na pasta do JDK do javac
$jarTool = (Get-Command jar -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1).Source
if (-not $jarTool) {
    $ErrorActionPreference = "Continue"
    $line = javac "-J-XshowSettings:properties" -version 2>&1 | ForEach-Object { "$_" } |
        Where-Object { $_ -match "java\.home = " } | Select-Object -First 1
    $ErrorActionPreference = "Stop"
    if (-not $line) { throw "JDK nao encontrado" }
    $jarTool = Join-Path ($line -split "= ", 2)[1].Trim() "bin/jar"
}

if (Test-Path build) { Remove-Item build -Recurse -Force }
New-Item -ItemType Directory -Force build/classes, build/jar, dist | Out-Null

$src = Get-ChildItem src -Recurse -Filter *.java
$cp = $jocl
if ($mpj) {
    $cp += "$sep$env:MPJ_HOME/lib/mpj.jar"
    Write-Host "MPJ: ativado ($env:MPJ_HOME)"
} else {
    $src = $src | Where-Object { $_.Directory.Name -ne "mpj" }
    Write-Host "MPJ: desativado (defina MPJ_HOME)"
}

javac --release 17 -encoding UTF-8 -d build/classes -cp $cp $src.FullName
Check "javac"
Copy-Item src/dna/gpu/motif_search.cl build/classes/dna/gpu/

# jar unico: classes + JOCL + MPJ
Copy-Item build/classes/* build/jar -Recurse
$libs = @($jocl)
if ($mpj) {
    # a ordem importa: mpiExp por ultimo
    foreach ($j in "log4j-1.2.11", "xdev", "smpdev", "mpjbuf", "mpi", "mpjdev", "mpiExp") {
        $libs += (Resolve-Path "$env:MPJ_HOME/lib/$j.jar").Path
    }
}
Push-Location build/jar
foreach ($lib in $libs) { & $jarTool --extract --file $lib; Check "jar" }
if (Test-Path META-INF) { Remove-Item META-INF -Recurse -Force }
Pop-Location

if ($mpj) {
    Copy-Item "$env:MPJ_HOME/conf/mpjexpress.conf" build/jar/dna/mpj/
    New-Item -ItemType Directory -Force build/jar/META-INF/licenses | Out-Null
    Copy-Item "$env:MPJ_HOME/LICENSE.txt" build/jar/META-INF/licenses/MPJExpress-LICENSE.txt
}

Set-Content build/manifest.txt "Main-Class: dna.Main`nEnable-Native-Access: ALL-UNNAMED" -Encoding ascii
& $jarTool --create --file dist/TrabalhoDNA.jar --manifest build/manifest.txt -C build/jar .
Check "jar"
Write-Host "OK -> dist/TrabalhoDNA.jar"
