<#
.SYNOPSIS
  Start the Pillion PC test rig: emulator (or phone), hub + local server, Sim Chat,
  Pillion debug build, and optionally Google's Desktop Head Unit.

.EXAMPLE
  sim\run.ps1                 # emulator + pretend head unit in the console
  sim\run.ps1 -Build          # rebuild both APKs first
  sim\run.ps1 -Dhu            # also open the Desktop Head Unit (real Android Auto screens)
  sim\run.ps1 -Device RFGL21QY5GR   # use a USB phone instead of the emulator
  sim\run.ps1 -Play -Dhu -Device X  # the Google Play build (Car App Library screens, group map)
#>
param(
    [switch]$Build,         # rebuild the APKs
    [switch]$Dhu,           # start the Desktop Head Unit too
    [switch]$Reset,         # fresh sim data (new rider key)
    [switch]$Play,          # the Google Play build instead of the GitHub one (USB phone only)
    [string]$Device = "",   # adb serial; default: the emulator
    [string]$Avd = "Pillion_Phone",
    [string]$DhuSize = "800x480"   # 800x480, 1280x720 or 1920x1080
)
$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
$sdk = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, "$HOME\Android\Sdk", "$env:LOCALAPPDATA\Android\Sdk") |
    Where-Object { $_ -and (Test-Path "$_\platform-tools\adb.exe") } | Select-Object -First 1
if (-not $sdk) { throw "Android SDK not found (set ANDROID_HOME)" }
$adb = "$sdk\platform-tools\adb.exe"
$py = "$root\server\.venv\Scripts\python.exe"

function Say($m) { Write-Host "» $m" -ForegroundColor Cyan }

# 1. Device: the emulator unless a phone was named.
if (-not $Device) {
    $running = & $adb devices | Select-String "^emulator-\d+\s+device" | ForEach-Object { ($_ -split "\s+")[0] } | Select-Object -First 1
    if (-not $running) {
        Say "Starting emulator $Avd"
        Start-Process "$sdk\emulator\emulator.exe" -ArgumentList "-avd $Avd -no-boot-anim -netdelay none -netspeed full"
        & $adb wait-for-device
        $running = & $adb devices | Select-String "^emulator-\d+\s+device" | ForEach-Object { ($_ -split "\s+")[0] } | Select-Object -First 1
    }
    $Device = $running
}
$d = @("-s", $Device)
Say "Waiting for $Device to finish booting"
while ((& $adb @d shell getprop sys.boot_completed 2>$null) -ne "1") { Start-Sleep 2 }

# The emulator reaches this PC as 10.0.2.2. A USB phone reaches it through
# adb reverse (its 127.0.0.1:8699/8790 tunnel back over the cable), so no firewall changes.
if ($Device -like "emulator-*") { $pc = "10.0.2.2" } else {
    $pc = "127.0.0.1"
    & $adb -s $Device reverse tcp:8699 tcp:8699 | Out-Null
    & $adb -s $Device reverse tcp:8790 tcp:8790 | Out-Null
    Say "Phone mode: ports 8699 and 8790 tunnelled over USB (adb reverse)"
}

# 2. APKs.
$flavor = if ($Play) { "play" } else { "github" }
$pillionApk = "$root\app\build\outputs\apk\$flavor\debug\app-$flavor-debug.apk"
$simApk = "$root\sim\simchat\build\outputs\apk\debug\simchat-debug.apk"
if ($Build -or -not (Test-Path $pillionApk) -or -not (Test-Path $simApk)) {
    Say "Building Pillion (debug) and Sim Chat"
    Push-Location $root; & .\gradlew.bat ":app:assemble$(if ($Play) { "Play" } else { "Github" })Debug" :simchat:assembleDebug -q; Pop-Location
    if ($LASTEXITCODE) { throw "build failed" }
}

# 3. Sim data and the hub (which also runs the Pillion server).
if ($Reset -or -not (Test-Path "$root\sim\data\config.json")) {
    & $py "$root\sim\setup_data.py" $(if ($Reset) { "--reset" })
}
$hubUp = $false
try { Invoke-RestMethod http://127.0.0.1:8790/car/state -TimeoutSec 2 | Out-Null; $hubUp = $true } catch {}
if (-not $hubUp) {
    Say "Starting hub + Pillion server (new window)"
    $env:SIM_DEVICE = $Device
    Start-Process pwsh -ArgumentList "-NoExit", "-Command", "`$host.UI.RawUI.WindowTitle='Pillion sim hub'; & '$py' '$root\sim\hub.py'"
    for ($i = 0; $i -lt 30 -and -not $hubUp; $i++) {
        Start-Sleep 1
        try { Invoke-RestMethod http://127.0.0.1:8790/car/state -TimeoutSec 2 | Out-Null; $hubUp = $true } catch {}
    }
}

# 4. Install and set up both apps.
Say "Installing Sim Chat and Pillion (debug)"
& $adb @d install -r -g $simApk | Out-Null
if ($Play -and $Device -like "emulator-*") { throw "-Play needs a USB phone: the Play build only talks https, except to 127.0.0.1" }
& $adb @d install -r -g $pillionApk | Out-Null
& $adb @d shell cmd notification allow_listener ca.pillion.debug/ca.pillion.messages.MessageListener
& $adb @d shell pm grant ca.pillion.debug android.permission.ACCESS_BACKGROUND_LOCATION 2>$null
# Lets the riding screen come up over other apps when a message arrives.
& $adb @d shell appops set ca.pillion.debug SYSTEM_ALERT_WINDOW allow 2>$null
$token = (Get-Content "$root\sim\data\rider.json" | ConvertFrom-Json).token
# With the DHU, Android Auto really is connected; without it, pretend the car is.
$alwaysOn = if ($Dhu) { "false" } else { "true" }
& $adb @d shell am broadcast -n ca.pillion.debug/ca.pillion.SimConfigReceiver `
    --es server "http://${pc}:8699" --es token $token --ez always_on $alwaysOn | Out-Null
& $adb @d shell am start -n ca.pillion.debug/ca.pillion.MainActivity | Out-Null
Start-Sleep 2
& $adb @d shell am start -n ca.pillion.sim/.MainActivity --es hub "http://${pc}:8790" | Out-Null

# 5. Optional: the Desktop Head Unit.
if ($Dhu) {
    $dhuExe = "$sdk\extras\google\auto\desktop-head-unit.exe"
    $ini = "$root\sim\dhu.ini"
    (Get-Content $ini) -replace "^resolution\s*=.*", "resolution = $DhuSize" | Set-Content "$env:TEMP\pillion-dhu.ini"
    & $adb @d forward tcp:5277 tcp:5277 | Out-Null
    Say "Starting the Desktop Head Unit ($DhuSize). On the device: Android Auto > ⋮ > Start head unit server, first."
    Start-Process $dhuExe -ArgumentList "-c", "$env:TEMP\pillion-dhu.ini" -WorkingDirectory (Split-Path $dhuExe)
}

Start-Process "http://localhost:8790"
Say "Ready: console at http://localhost:8790"
