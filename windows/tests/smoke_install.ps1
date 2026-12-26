# Installs, updates and removes the packaged host for real, and checks what each of these leaves on
# the PC. Run it elevated, in a desktop session, on a PC that does not have CokacRemote.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Setup,
    [Parameter(Mandatory)][string]$Screenshots
)
$ErrorActionPreference = 'Stop'

$installDir = Join-Path $env:ProgramFiles 'CokacRemote'
$exe = Join-Path $installDir 'CokacRemote.exe'
$keyFile = Join-Path $env:ProgramData 'CokacRemote\local.key'
$uninstallKey = 'HKLM:\Software\Microsoft\Windows\CurrentVersion\Uninstall\CokacRemote'
if ((Test-Path -LiteralPath $installDir) -or (Test-Path -LiteralPath $uninstallKey)) {
    throw 'CokacRemote is already installed here. This test would remove it.'
}
$Setup = (Resolve-Path -LiteralPath $Setup).Path
$Screenshots = (New-Item -ItemType Directory -Force $Screenshots).FullName

Add-Type -AssemblyName System.Drawing, System.Windows.Forms
Add-Type -Namespace Smoke -Name User32 -MemberDefinition @'
[DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern IntPtr FindWindowW(string cls, string title);
[DllImport("user32.dll")] public static extern bool PostMessageW(IntPtr hwnd, uint msg, IntPtr w, IntPtr l);
[DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hwnd);
'@

$script:failures = 0
function Check([bool]$Ok, [string]$What) {
    if ($Ok) { Write-Host "ok    $What" } else { Write-Host "FAIL  $What"; $script:failures++ }
}

function Wait-Until([scriptblock]$Condition, [int]$Seconds = 60) {
    $end = (Get-Date).AddSeconds($Seconds)
    while ((Get-Date) -lt $end) {
        if (& $Condition) { return $true }
        Start-Sleep -Milliseconds 500
    }
    return $false
}

# Start-Process -Wait would also wait for the host that setup leaves running.
function Invoke-Program([string]$File, [string[]]$Arguments) {
    $process = Start-Process -FilePath $File -ArgumentList $Arguments -PassThru
    $null = $process.Handle
    if (-not $process.WaitForExit(180000)) { throw "Timed out: $File $Arguments" }
    return $process.ExitCode
}

function Save-Screenshot([string]$Name) {
    $bounds = [System.Windows.Forms.SystemInformation]::VirtualScreen
    $bitmap = [System.Drawing.Bitmap]::new($bounds.Width, $bounds.Height)
    $graphics = [System.Drawing.Graphics]::FromImage($bitmap)
    $graphics.CopyFromScreen($bounds.Location, [System.Drawing.Point]::Empty, $bounds.Size)
    $bitmap.Save((Join-Path $Screenshots "$Name.png"))
    $graphics.Dispose()
    $bitmap.Dispose()
}

# The answer of the installed host to one request: its HTTP status, then its body.
function Invoke-Host([string]$Path, [string[]]$Headers = @(), [string]$Body = '') {
    $arguments = @('-s', '-m', '10', '-w', "`n%{http_code}")
    foreach ($header in $Headers) { $arguments += @('-H', $header) }
    if ($Body) { $arguments += @('-H', 'Origin: http://127.0.0.1:17581', '--data-binary', $Body) }
    $lines = @(& curl.exe @arguments "http://127.0.0.1:17581$Path")
    return [pscustomobject]@{ Status = $lines[-1]; Body = ($lines | Select-Object -SkipLast 1) -join "`n" }
}

function Get-LocalKeyHeader { "X-CokacRemote-Local: $((Get-Content -LiteralPath $keyFile -Raw).Trim())" }

function Get-HostProcess {
    Get-CimInstance Win32_Process -Filter "Name = 'CokacRemote.exe'" | ForEach-Object {
        $sid = (Invoke-CimMethod -InputObject $_ -MethodName GetOwnerSid -ErrorAction SilentlyContinue).Sid
        [pscustomobject]@{ Id = $_.ProcessId; System = $sid -eq 'S-1-5-18'; CommandLine = $_.CommandLine }
    }
}

function Get-HostService {
    Get-CimInstance Win32_Service | Where-Object { "$($_.Name) $($_.PathName)" -match 'cokacremote' }
}

function Test-Installed([string]$When, [bool]$Service) {
    $answers = Wait-Until {
        (Test-Path -LiteralPath $keyFile) -and (Invoke-Host '/api/status' (Get-LocalKeyHeader)).Status -eq '200'
    }
    Check $answers "${When}: the host answers the panel"

    $services = @(Get-HostService)
    $processes = @(Get-HostProcess)
    $processes | ForEach-Object { Write-Host "      process $($_.Id) SYSTEM=$($_.System) $($_.CommandLine)" }
    $asSystem = @($processes | Where-Object System)
    if ($Service) {
        Check ($services.Count -eq 1 -and $services[0].StartName -eq 'LocalSystem' -and $services[0].State -eq 'Running') "${When}: one service, running as SYSTEM"
        Check ($asSystem.Count -gt 0) "${When}: the host runs as SYSTEM"
    } else {
        Check ($services.Count -eq 0) "${When}: no service"
        Check ($asSystem.Count -eq 0) "${When}: nothing runs as SYSTEM"
        Check ($processes.Count -gt 0) "${When}: the host runs as the user"
    }
    $tasks = @(Get-ScheduledTask | Where-Object { "$($_.TaskName) $($_.Actions.Execute)" -match 'cokacremote' })
    Check ($tasks.Count -eq 0) "${When}: no scheduled task"
    $run = Get-ItemProperty 'HKLM:\Software\Microsoft\Windows\CurrentVersion\Run'
    Check (-not ($run.PSObject.Properties.Value -match 'cokacremote')) "${When}: nothing starts for every user"

    $rules = @(Get-NetFirewallRule -DisplayName 'CokacRemote*' -ErrorAction SilentlyContinue)
    $protocols = @($rules | Get-NetFirewallPortFilter | Select-Object -ExpandProperty Protocol)
    Check ($rules.Count -gt 0 -and -not ($protocols -ne 'UDP')) "${When}: the firewall lets in UDP only ($protocols)"
    $listening = @(Get-NetTCPConnection -State Listen | Where-Object OwningProcess -In $processes.Id)
    Check ($listening.Count -gt 0 -and -not ($listening.LocalAddress -ne '127.0.0.1')) "${When}: listens on 127.0.0.1 only ($($listening.LocalPort))"

    foreach ($path in '/', '/api/device', '/api/status', '/api/peers', '/api/clipboard') {
        Check ((Invoke-Host $path).Status -eq '403') "${When}: $path without the local key is refused"
    }
    $claims = 'Host: pc.example.ts.net:7443', 'X-Forwarded-For: 100.64.0.99', 'Tailscale-User-Login: someone'
    Check ((Invoke-Host '/api/status' $claims).Status -eq '403') "${When}: a program that poses as Tailscale is refused"
    Check ((Invoke-Host '/api/status' @((Get-LocalKeyHeader), 'X-Forwarded-For: 100.64.0.99')).Status -eq '403') "${When}: the local key is no use to another device"
}

function Test-PasswordSet([string]$When) {
    $status = Invoke-Host '/api/status' (Get-LocalKeyHeader)
    Check (($status.Body | ConvertFrom-Json).passwordSet -eq $true) "${When}: the remote password is still set"
}

Check ((Invoke-Program $Setup '/VERYSILENT') -eq 0) 'silent setup'
Test-Installed 'silent setup' $false

# The record has the right form and belongs to no known password.
$record = '$argon2id$v=19$m=65536,t=3,p=1$' + ('A' * 22) + '$' + ('A' * 43)
Check ((Invoke-Host '/api/password' (Get-LocalKeyHeader) $record).Status -eq '200') 'set a remote password'

# What a person gets who opens setup and presses Install without touching the boxes.
Start-Process -FilePath $Setup
$script:window = [IntPtr]::Zero
$opened = Wait-Until { ($script:window = [Smoke.User32]::FindWindowW('CokacRemote.SetupWindow', [NullString]::Value)) -ne [IntPtr]::Zero }
Check $opened 'the setup window opens'
if ($opened) {
    $press = { [void][Smoke.User32]::PostMessageW($script:window, 0x0111, [IntPtr]15, [IntPtr]0) } # WM_COMMAND, IdAction
    [void][Smoke.User32]::SetForegroundWindow($script:window)
    Start-Sleep 2
    Save-Screenshot 'setup'
    Remove-ItemProperty -LiteralPath $uninstallKey -Name DisplayVersion
    & $press
    $done = Wait-Until {
        (Get-ItemProperty -LiteralPath $uninstallKey).PSObject.Properties['DisplayVersion'] -and
            -not (@(Get-HostProcess).CommandLine -match '--run-install')
    } 120
    Check $done 'the setup window installs'
    Start-Sleep 2
    Save-Screenshot 'setup-done'
    & $press # Opens the panel and closes setup.
    Check (Wait-Until { [Smoke.User32]::FindWindowW('CokacRemote.SetupWindow', [NullString]::Value) -eq [IntPtr]::Zero }) 'the setup window closes'
    Test-Installed 'setup window' $false
    Test-PasswordSet 'setup window'
    Start-Sleep 3
    Save-Screenshot 'panel'
}

Check ((Invoke-Program $Setup '/VERYSILENT', '--remote-unlock') -eq 0) 'setup with --remote-unlock'
Test-Installed 'with --remote-unlock' $true
Test-PasswordSet 'with --remote-unlock'

Check ((Invoke-Program $Setup '/VERYSILENT') -eq 0) 'setup over the service'
Test-Installed 'over the service' $true

Check ((Invoke-Program $Setup '/VERYSILENT', '--no-remote-unlock') -eq 0) 'setup with --no-remote-unlock'
Test-Installed 'with --no-remote-unlock' $false
Test-PasswordSet 'with --no-remote-unlock'

# Removed while the service is there, so that this proves the service goes as well.
Check ((Invoke-Program $Setup '/VERYSILENT', '--remote-unlock') -eq 0) 'setup with --remote-unlock again'
Check (@(Get-HostService).Count -eq 1) 'the service is back'
# If the service cannot be removed, its program has to stay: whatever took its place would run as SYSTEM.
$access = (& sc.exe sdshow CokacRemote | Where-Object { $_ }) -join ''
foreach ($lock in @(
    @{ What = 'cannot remove'; Rights = 'CCLCSWLOCRRCWDWO' } # administrators may not stop or delete it
    @{ What = 'cannot even see'; Rights = 'RCWDWO' }         # nor ask about it
)) {
    $null = & sc.exe sdset CokacRemote "D:(A;;$($lock.Rights);;;BA)(A;;CCLCSWRPWPDTLOCRSDRCWDWO;;;SY)"
    Check ($LASTEXITCODE -eq 0) "lock the service: $($lock.What)"
    Check ((Invoke-Program $exe '--setup', '--uninstall', '/VERYSILENT') -ne 0) "uninstall reports a service it $($lock.What)"
    $null = & sc.exe sdset CokacRemote $access # Windows does not list a service to someone who may not ask about it.
    Check ($LASTEXITCODE -eq 0) "unlock the service: $($lock.What)"
    Test-Installed "after a service it $($lock.What)" $true
    Check (Test-Path -LiteralPath $uninstallKey) "after a service it $($lock.What): still in Installed apps"
}

Check ((Invoke-Program $exe '--setup', '--uninstall', '/VERYSILENT') -eq 0) 'uninstall'
Check (Wait-Until { -not (Test-Path -LiteralPath $installDir) }) 'uninstall: the folder is gone'
if (Test-Path -LiteralPath $installDir) { Get-ChildItem -LiteralPath $installDir -Recurse | ForEach-Object { Write-Host "      left $($_.FullName)" } }
Check (@(Get-HostProcess).Count -eq 0) 'uninstall: nothing runs'
Check (@(Get-HostService).Count -eq 0) 'uninstall: no service'
Check (@(Get-NetFirewallRule -DisplayName 'CokacRemote*' -ErrorAction SilentlyContinue).Count -eq 0) 'uninstall: no firewall rule'
Check (-not (Test-Path -LiteralPath $uninstallKey)) 'uninstall: no entry in Installed apps'
Check ([Environment]::GetEnvironmentVariable('Path', 'Machine') -notmatch 'CokacRemote') 'uninstall: not on PATH'

if ($script:failures) { throw "$($script:failures) install checks failed" }
Write-Host 'smoke_install: PASS'
