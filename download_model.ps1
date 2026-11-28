# Downloads the offline English speech model and places it inside the app (Windows).
# Run once from the project folder before building:
#   powershell -ExecutionPolicy Bypass -File download_model.ps1
$ErrorActionPreference = "Stop"
$Model = "vosk-model-small-en-us-0.15"
$Dest  = "app\src\main\assets\model-en-us"
Set-Location $PSScriptRoot

$Zip = Join-Path $env:TEMP "$Model.zip"
Invoke-WebRequest -Uri "https://alphacephei.com/vosk/models/$Model.zip" -OutFile $Zip
if (Test-Path $Dest) { Remove-Item $Dest -Recurse -Force }
$Tmp = Join-Path $env:TEMP $Model
if (Test-Path $Tmp) { Remove-Item $Tmp -Recurse -Force }
Expand-Archive -Path $Zip -DestinationPath $env:TEMP
New-Item -ItemType Directory -Force -Path "app\src\main\assets" | Out-Null
Move-Item $Tmp $Dest
Write-Host "Done: model placed in $Dest"
