# Starts the Dispatch Tracker, but not before SQL Server can actually answer.
#
# At boot the application used to lose a race with SQL Server: it tried to connect, got
# "Connection refused" on 1433, and exited. Task Scheduler does not retry that, because an action
# that exits non-zero still counts as a task that ran, so the site simply stayed down.
#
# This waits for the database to answer a real query before handing over to Java, and runs Java in
# the foreground so the task stays Running for as long as the application is up. Paired with a
# repeating trigger and MultipleInstances=IgnoreNew, that makes the whole thing self-healing: while
# the app is alive the repeat does nothing, and if it ever dies the next repeat brings it back.

$ErrorActionPreference = 'Stop'

$AppDir   = 'C:\Dispatch Tracker System'
$Java     = 'C:\Java\jdk-17.0.19+10\bin\java.exe'
$Jar      = Join-Path $AppDir 'target\invoice-tracker-1.0.0.jar'
$SqlCmd   = 'C:\Program Files\Microsoft SQL Server\Client SDK\ODBC\170\Tools\Binn\sqlcmd.exe'
$StartLog = Join-Path $AppDir 'autostart.log'
$WaitMinutes = 15

function Note($msg) {
    $line = '{0}  {1}' -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $msg
    Add-Content -Path $StartLog -Value $line
}

# A real query, not just an open port: SQL Server accepts connections on 1433 a little before it has
# finished recovering its databases. Errors are swallowed deliberately - sqlcmd writes its refusals
# to stderr, which under ErrorActionPreference='Stop' would otherwise abort this script on the first
# attempt instead of letting it wait, which is the whole point of the loop.
function Test-Database {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'SilentlyContinue'
    try {
        & $SqlCmd -S localhost,1433 -U sa -P 'sa@123.' -d ameya_dispatch -C -l 5 -Q 'SELECT 1' 2>&1 | Out-Null
        return ($LASTEXITCODE -eq 0)
    } catch {
        return $false
    } finally {
        $ErrorActionPreference = $previous
    }
}

# Already serving? Then this is a repeat trigger doing its rounds; leave it alone.
if (Get-NetTCPConnection -LocalPort 443 -State Listen -ErrorAction SilentlyContinue) { exit 0 }

Note 'Port 443 is free - preparing to start the Dispatch Tracker.'

$deadline = (Get-Date).AddMinutes($WaitMinutes)
$dbReady  = $false
while ((Get-Date) -lt $deadline) {
    if (Test-Database) { $dbReady = $true; break }
    Start-Sleep -Seconds 10
}

if (-not $dbReady) {
    Note ('SQL Server did not answer within {0} minutes - giving up; the next run will retry.' -f $WaitMinutes)
    exit 1
}

Note 'SQL Server is answering. Starting the application.'
Set-Location $AppDir
& $Java "-Djava.library.path=C:\Java\mssql-jdbc-auth" -jar $Jar
Note ('Application exited with code {0}.' -f $LASTEXITCODE)
exit $LASTEXITCODE
