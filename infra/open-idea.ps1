param([string]$IdeaExe)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
Set-Location -LiteralPath $root
$jdk = Join-Path $root '.local/jdk25'
if (!(Test-Path "$jdk/bin/javac.exe") -or (& "$jdk/bin/javac.exe" -version) -ne 'javac 25.0.5.1') {
  throw 'Install Temurin 25.0.5.1 in .local/jdk25. See docs/ide.md.'
}
if (!$IdeaExe) { $IdeaExe = Join-Path $root '.local/idea25/bin/idea64.exe' }
if (!(Test-Path -LiteralPath $IdeaExe -PathType Leaf)) {
  throw 'Specify -IdeaExe for a compatible IntelliJ IDEA installation. See docs/ide.md.'
}

$env:JAVA_HOME = $jdk
$env:Path = "$jdk\bin;$env:Path"
if ($IdeaExe -eq (Join-Path $root '.local/idea25/bin/idea64.exe')) {
  $profile = Join-Path $root '.local/ide/idea25'
  New-Item -ItemType Directory -Force -Path $profile | Out-Null
  $env:IDEA_PROPERTIES = Join-Path $profile 'idea.properties'
  $base = $profile.Replace('\', '/')
  $locations = @(
    "idea.config.path=$base/config",
    "idea.system.path=$base/system",
    "idea.plugins.path=$base/plugins",
    "idea.log.path=$base/log"
  )
  [IO.File]::WriteAllLines($env:IDEA_PROPERTIES, $locations, [Text.UTF8Encoding]::new($false))
  $env:GRADLE_USER_HOME = Join-Path $root '.local/ide/gradle-home'
}
Start-Process -FilePath $IdeaExe -ArgumentList ('"' + $root + '"') -WorkingDirectory $root
