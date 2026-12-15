# Copies the exported W2N models (w2n/meanvc2/export/w2n_c3, ~185 MB + the 388 MB voiceprint encoder) to the phone, where W2N Demo reads them:
#   /sdcard/Android/data/com.w2n.demo/files/models/w2n_c3/
# Usage: .\tools\push-models.ps1 [-Serial <adb serial>] [-Src <export dir>]
# Install and open the app once first (Android creates its files folder then). Then tap 重新載入模型 in the app.
param(
    [string]$Serial = "",
    [string]$Src = "$PSScriptRoot\..\..\..\..\w2n\meanvc2\export\w2n_c3"
)
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$s = @(); if ($Serial) { $s = @("-s", $Serial) }
$dst = "/sdcard/Android/data/com.w2n.demo/files/models/w2n_c3"
$Src = (Resolve-Path $Src).Path
& $adb @s shell mkdir -p $dst
foreach ($f in "meta.json", "spk.bin", "frontend.onnx", "vocoder.onnx", "dit.onnx", "asr.onnx", "spk_enc.onnx") {
    Write-Host "push $f"
    & $adb @s push "$Src\$f" "$dst/$f"
    if ($LASTEXITCODE -ne 0) { Write-Error "push $f failed"; exit 1 }
}
& $adb @s shell ls -l $dst
