#requires -Version 5.1
<#
.SYNOPSIS
  Standalone reproducer for the JavaFX/DirectWrite crash in
  JFXTextRendererGetGlyphOffsets (javafx_font.dll +0x7518 on Windows).

.DESCRIPTION
  Shows a conversation column with a collapsed "agent activity" summary row. For
  every case it performs two clicks - expand the summary row, then expand the tool
  row's detail - and lets the toolkit pulse do the layout in between. The detail
  label is laid out for the first time inside that pulse, which is where the JVM
  dies.

  Default case: cases\minimal-03AA-1C7B.txt, two characters. It crashes on the
  affected machine in a few seconds; the same text does not crash elsewhere.

.EXAMPLE
  pwsh -File run-repro.ps1
  # -> one case, fresh JVM, ~5 s, EXCEPTION_ACCESS_VIOLATION at RVA 0x7518

.EXAMPLE
  pwsh -File run-repro.ps1 -Cases cases\minimal-03AA-1C7B.txt -Count 3
  # -> three runs, one JVM each, to show it is deterministic

.EXAMPLE
  pwsh -File run-repro.ps1 -List
  # -> case index, length and escaped preview of every case

.NOTES
  Needs a full JDK (javac + java) and the JavaFX jars. Everything can be passed
  explicitly: -Jdk <jdk home>, -FxDir <dir with javafx-*-win.jar>.
#>
[CmdletBinding()]
param(
  # matrix = synthetic tool output; session = recorded snapshot; file = -Cases only;
  # both = matrix + session. Without -Mode, giving -Cases selects "file".
  [ValidateSet('both', 'matrix', 'session', 'file')]
  [string]$Mode = 'matrix',

  # Session snapshot to replay. Defaults to the newest one under ~/.fablecode.
  [string]$Session = '',

  # Replay every "detailLines" array of the session joined with "\n" (the label
  # text the application shows when the activity group expands).
  [switch]$SessionDetail,

  # Case file: one case per line, \n \t \\ \uXXXX escapes.
  [string]$Cases = '',

  # First case index, for bisecting after a crash.
  [int]$Start = 0,

  # How many cases to run from -Start; 1 runs a single case in a fresh JVM.
  [int]$Count = 0,

  # Expand / expand-detail / collapse cycles per case.
  [int]$Burst = 1,

  # Pulses to stay expanded before collapsing.
  [int]$Dwell = 4,

  # Also call prefWidth / prefHeight directly after the detail expands.
  [switch]$Probe,

  # Do not auto-run; click the summary row yourself (1 = group, 2 = detail, 3 = next).
  [switch]$Manual,

  # KB of short-lived junk allocated before every pulse (0 = off).
  [int]$Gc = 0,

  # CSS font family list (the application uses JetBrains Mono for this label).
  [string]$Font = 'JetBrains Mono',

  # CSS font size in px (the application's code font is 14).
  [double]$Size = 14,

  # -fx-font-smoothing-type for the whole scene; the application writes lcd.
  [string]$Smoothing = 'lcd',

  # Loaded with Font.loadFont so the shaped font resource matches the application.
  [string]$FontFile = '',

  # Clear the font factory cache before every case (fresh PrismFontFile each shape).
  [switch]$ColdFont,

  # Scene width (conversation column width).
  [int]$Width = 760,

  # Output directory for repro.log / current-case.txt / hs_err*.
  [string]$Out = '',

  # JDK home or a java/javac executable. Defaults to JAVA_HOME, then a bundled
  # runtime, then PATH.
  [string]$Jdk = '',

  # Directory holding javafx-*-win.jar. Defaults to .\lib, then a JavaFX SDK
  # folder next to this script, then the application's app directory.
  [string]$FxDir = '',

  # Print case text verbatim instead of escaping non-ASCII characters.
  [switch]$RawPreview,

  # Also write a minidump on crash (hundreds of MB, needs the JVM flag).
  [switch]$CoreDump,

  # Print every case index/length/preview and exit.
  [switch]$List
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
if (-not $Out) { $Out = Join-Path $root 'out' }
New-Item -ItemType Directory -Force -Path $Out | Out-Null

# -Cases alone means "run just this file"; do not append the 113 matrix cases.
# With no case source at all, fall back to the bundled minimal case, so a bare
# run of this script is the one-command reproduction.
if (-not $PSBoundParameters.ContainsKey('Mode')) {
  if ($PSBoundParameters.ContainsKey('Cases')) {
    $Mode = 'file'
  } else {
    $minimal = Join-Path $root 'cases\minimal-03AA-1C7B.txt'
    if ((Test-Path $minimal) -and -not $Session) {
      $Cases = $minimal
      $Mode = 'file'
    }
  }
}

function Find-JdkTool([string]$tool) {
  $candidates = @()
  if ($Jdk) {
    $candidates += (Join-Path $Jdk "bin\$tool.exe")
    $candidates += $Jdk
  }  if ($env:JAVA_HOME) { $candidates += (Join-Path $env:JAVA_HOME "bin\$tool.exe") }
  $candidates += (Join-Path $root "jdk\bin\$tool.exe")
  $bundled = @(Get-ChildItem $root -Directory -Filter 'jdk*' -ErrorAction SilentlyContinue)
  foreach ($dir in $bundled) { $candidates += (Join-Path $dir.FullName "bin\$tool.exe") }
  $repoRuntime = Join-Path (Join-Path $root '..\..\dist\FableCode\runtime\bin') "$tool.exe"
  $candidates += $repoRuntime
  foreach ($path in $candidates) {
    if ($path -and (Test-Path $path)) { return (Resolve-Path $path).Path }
  }
  $found = Get-Command $tool -ErrorAction SilentlyContinue
  if ($found) { return $found.Source }
  return ''
}

function Find-FxJars() {
  $dirs = @()
  if ($FxDir) { $dirs += $FxDir }
  if ($env:JAVAFX_LIB) { $dirs += $env:JAVAFX_LIB }
  $dirs += (Join-Path $root 'lib')
  $sdk = @(Get-ChildItem $root -Directory -Filter 'javafx-sdk*' -ErrorAction SilentlyContinue)
  foreach ($dir in $sdk) { $dirs += (Join-Path $dir.FullName 'lib') }
  $dirs += (Join-Path $root '..\..\dist\FableCode\app')
  if ($env:LOCALAPPDATA) {
    $dirs += (Join-Path $env:LOCALAPPDATA 'Programs\FableCode\app')
    $dirs += (Join-Path $env:LOCALAPPDATA 'FableCode\app')
  }
  foreach ($dir in $dirs) {
    if ($dir -and (Test-Path $dir)) {
      $jars = @(Get-ChildItem $dir -Filter 'javafx-*-win.jar' -ErrorAction SilentlyContinue)
      if ($jars.Count -ge 3) { return @($jars | ForEach-Object { $_.FullName }) }
    }
  }
  if ($env:USERPROFILE) {
    $m2 = Join-Path $env:USERPROFILE '.m2\repository\org\openjfx'
    if (Test-Path $m2) {
      $jars = @(Get-ChildItem $m2 -Recurse -Filter 'javafx-*-win.jar' -ErrorAction SilentlyContinue)
      if ($jars.Count -ge 3) { return @($jars | ForEach-Object { $_.FullName }) }
    }
  }
  return @()
}

function Find-FontFile() {
  if ($FontFile) { return $FontFile }
  $candidates = @(
    (Join-Path $root 'fonts\JetBrainsMono-Regular.ttf'),
    (Join-Path $root '..\..\app\src\main\resources\fonts\jetbrains-mono\JetBrainsMono-Regular.ttf')
  )
  foreach ($path in $candidates) {
    if (Test-Path $path) { return (Resolve-Path $path).Path }
  }
  return ''
}

$java = Find-JdkTool 'java'
$javac = Find-JdkTool 'javac'
if (-not $java -or -not $javac) {
  throw 'A full JDK is required (javac + java). Install JDK 25 and pass -Jdk <jdk home>, or set JAVA_HOME.'
}
$fxJars = Find-FxJars
if ($fxJars.Count -lt 3) {
  throw 'JavaFX jars not found. Pass -FxDir <dir containing javafx-*-win.jar> or copy them into .\lib.'
}
$FontFile = Find-FontFile
$classPath = ($fxJars -join ';')

$classes = Join-Path $Out 'classes'
New-Item -ItemType Directory -Force -Path $classes | Out-Null
$sources = @(Get-ChildItem $root -Filter '*.java' | ForEach-Object { $_.FullName })

Write-Host ''
Write-Host 'JavaFX glyph-offset crash reproducer'
Write-Host "  java   : $java"
Write-Host "  javac  : $javac"
Write-Host "  javafx : $($fxJars.Count) jars from $(Split-Path $fxJars[0] -Parent)"
if ($FontFile) {
  Write-Host "  font   : $Font $Size px $Smoothing via Font.loadFont($(Split-Path $FontFile -Leaf))"
} else {
  Write-Host "  font   : $Font $Size px $Smoothing (no font file found, using the installed face)"
}
Write-Host "  out    : $Out"

& $javac -encoding UTF-8 -cp $classPath -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw "compilation failed ($LASTEXITCODE)" }

if (-not $Session -and ($Mode -eq 'session' -or $Mode -eq 'both')) {
  $sessions = Join-Path $env:USERPROFILE '.fablecode\data\sessions'
  if (Test-Path $sessions) {
    $Session = (Get-ChildItem $sessions -Filter '*.json' | Sort-Object LastWriteTime |
      Select-Object -Last 1).FullName
  }
}

$reproArgs = @()
$sessionSwitch = if ($SessionDetail) { '--session-detail' } else { '--session' }
switch ($Mode) {
  'matrix' { $reproArgs += '--matrix' }
  'session' { $reproArgs += @($sessionSwitch, $Session) }
  'file' { }
  'both' { $reproArgs += @('--matrix', $sessionSwitch, $Session) }
}
if ($Cases) { $reproArgs += @('--file', (Resolve-Path $Cases).Path) }
$reproArgs += @('--out', $Out, '--start', $Start, '--burst', $Burst, '--dwell', $Dwell,
  '--width', $Width, '--font', $Font, '--size', $Size, '--smoothing', $Smoothing)
if ($Count -gt 0) { $reproArgs += @('--count', $Count) }
if ($Gc -gt 0) { $reproArgs += @('--gc', $Gc) }
if ($FontFile) { $reproArgs += @('--fontfile', $FontFile) }
if ($Probe) { $reproArgs += '--probe' }
if ($Manual) { $reproArgs += '--manual' }
if ($ColdFont) { $reproArgs += '--cold-font' }
if ($RawPreview) { $reproArgs += '--raw-preview' }
if ($List) { $reproArgs += '--list' }

$jvmArgs = @("-XX:ErrorFile=$Out\hs_err_%p.log")
if ($CoreDump) { $jvmArgs += '-XX:+CreateCoredumpOnCrash' }
$jvmArgs += @('-cp', "$classes;$classPath", 'Repro')

Write-Host ''
Write-Host ('java ' + ($jvmArgs -join ' ') + ' ' + ($reproArgs -join ' '))
Write-Host ''

Remove-Item Env:JAVA_TOOL_OPTIONS -ErrorAction SilentlyContinue
& $java @jvmArgs @reproArgs
$code = $LASTEXITCODE

$log = Join-Path $Out 'repro.log'
$case = Join-Path $Out 'current-case.txt'
$hsErr = @(
  Get-ChildItem $Out -Filter 'hs_err*.log' -ErrorAction SilentlyContinue
  Get-ChildItem $root -Filter 'hs_err*.log' -ErrorAction SilentlyContinue
) | Sort-Object LastWriteTime -Descending | Select-Object -First 1

Write-Host ''
Write-Host "exit code: $code"
if (Test-Path $log) {
  Write-Host '--- last log lines ---'
  Get-Content $log -Encoding UTF8 -Tail 8 | ForEach-Object { Write-Host $_ }
}

if ($hsErr) {
  $fault = Select-String -Path $hsErr.FullName -Pattern 'EXCEPTION_ACCESS_VIOLATION|reading address|JFXTextRenderer|renderShape' -Encoding UTF8 |
    ForEach-Object { $_.Line.Trim() } | Select-Object -First 4
  Write-Host ''
  Write-Host 'CRASH CONFIRMED (native fault, JVM died).' -ForegroundColor Yellow
  foreach ($line in $fault) { Write-Host "  $line" }
  Write-Host ''
  Write-Host 'Attach these files to the bug report:'
  Write-Host "  $($hsErr.FullName)"
  if (Test-Path $log) { Write-Host "  $log" }
  if (Test-Path $case) { Write-Host "  $case" }
} elseif ($code -ne 0) {
  Write-Host ''
  Write-Host "The JVM exited with $code but wrote no hs_err - not the DirectWrite fault." -ForegroundColor Yellow
  Write-Host 'Check the log tail above (an OutOfMemoryError also exits non-zero).'
} else {
  Write-Host ''
  Write-Host 'No crash in this run. On the affected machine try -Count 3, or -ColdFont.'
}
