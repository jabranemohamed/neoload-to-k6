# Prépare le runtime Playwright du plugin (%USERPROFILE%\.neotys\playwright-runtime) SANS npm ni nodejs.org,
# pour les postes où Node.js n'est pas installé et où le proxy bloque nodejs.org et le CDN des navigateurs Playwright.
#
#   - node.exe et playwright-core : extraits du pilote Playwright livré avec NeoLoad (lib\driver-bundle-<version>.jar) ;
#   - @playwright/test et playwright : téléchargés depuis registry.npmjs.org (même version), empreinte SHA-1 vérifiée ;
#   - navigateurs : ceux de NeoLoad (<NeoLoad>\browsers), trouvés par le plugin au lancement (PLAYWRIGHT_BROWSERS_PATH).
#
# Usage (PowerShell, sans droits administrateur) :
#   powershell -ExecutionPolicy Bypass -File tools\playwright-runtime\setup-from-neoload.ps1 [-NeoLoad "<dossier NeoLoad>"] [-Proxy http://hote:port]
# Vérifié le 15/11/2026 sur le poste GRDF : NeoLoad 2026.2 (Playwright 1.60.0, Node 24.15.0), proxy Zscaler.
param(
    [string]$NeoLoad = "",
    [string]$Proxy = $env:HTTPS_PROXY,
    [string]$Runtime = (Join-Path $env:USERPROFILE ".neotys\playwright-runtime")
)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

if (-not $NeoLoad) {
    $NeoLoad = @(Get-ChildItem "$env:LOCALAPPDATA\Programs", "C:\Program Files" -Directory -Filter "NeoLoad*" -ErrorAction SilentlyContinue |
        Where-Object { Test-Path (Join-Path $_.FullName "lib") } | Sort-Object Name -Descending | Select-Object -First 1 | ForEach-Object FullName)[0]
}
if (-not $NeoLoad -or -not (Test-Path "$NeoLoad\lib")) { throw "NeoLoad introuvable : passer -NeoLoad <dossier d'installation>" }
$bundle = Get-ChildItem "$NeoLoad\lib" -Filter "driver-bundle-*.jar" | Select-Object -First 1
if (-not $bundle) { throw "Pilote Playwright introuvable dans $NeoLoad\lib (driver-bundle-*.jar)" }
$version = $bundle.BaseName -replace '^driver-bundle-', ''
Write-Host "NeoLoad : $NeoLoad ; Playwright $version"

New-Item -ItemType Directory -Force "$Runtime\node", "$Runtime\node_modules\@playwright" | Out-Null
Remove-Item "$Runtime\node_modules\playwright-core" -Recurse -Force -ErrorAction SilentlyContinue

# 1. node.exe + playwright-core depuis le pilote de NeoLoad
$z = [IO.Compression.ZipFile]::OpenRead($bundle.FullName)
try {
    foreach ($e in $z.Entries) {
        if ($e.FullName -eq 'driver/win32_x64/node.exe') {
            [IO.Compression.ZipFileExtensions]::ExtractToFile($e, "$Runtime\node\node.exe", $true)
        } elseif ($e.FullName -like 'driver/win32_x64/package/*' -and -not $e.FullName.EndsWith('/')) {
            $dst = Join-Path "$Runtime\node_modules\playwright-core" ($e.FullName.Substring('driver/win32_x64/package/'.Length) -replace '/', '\')
            New-Item -ItemType Directory -Force (Split-Path $dst) | Out-Null
            [IO.Compression.ZipFileExtensions]::ExtractToFile($e, $dst, $true)
        }
    }
} finally { $z.Dispose() }
$sig = Get-AuthenticodeSignature "$Runtime\node\node.exe"
Write-Host ("node.exe " + (& "$Runtime\node\node.exe" --version) + " ; signature : " + $sig.Status)

# 2. @playwright/test et playwright depuis le registre npm (même version)
$tmp = Join-Path $env:TEMP ("pw-setup-" + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force $tmp | Out-Null
try {
    foreach ($p in @(@{ n = '@playwright/test'; d = "$Runtime\node_modules\@playwright\test" }, @{ n = 'playwright'; d = "$Runtime\node_modules\playwright" })) {
        $args = @('-s', '--ssl-revoke-best-effort', '--max-time', '120')
        if ($Proxy) { $args += @('-x', $Proxy) }
        $meta = ((& curl.exe @args "https://registry.npmjs.org/$($p.n)/$version") -join '') | ConvertFrom-Json
        $tgz = Join-Path $tmp ($meta.dist.tarball -replace '.*/', '')
        & curl.exe @args -o $tgz $meta.dist.tarball
        $sha = (Get-FileHash $tgz -Algorithm SHA1).Hash.ToLower()
        if ($sha -ne $meta.dist.shasum) { throw "Empreinte incorrecte pour $($p.n) $version" }
        Remove-Item $p.d -Recurse -Force -ErrorAction SilentlyContinue
        New-Item -ItemType Directory -Force $p.d | Out-Null
        tar -xzf $tgz -C $p.d --strip-components=1
        Write-Host "$($p.n) $version installé (sha1 vérifié)"
    }
} finally { Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue }

if (-not (Test-Path "$Runtime\package.json")) {
    Set-Content -Encoding utf8 "$Runtime\package.json" ('{ "name": "neoload-playwright-runtime", "private": true, "devDependencies": { "@playwright/test": "' + $version + '" } }')
}
Write-Host "Runtime prêt : $Runtime (navigateurs : $NeoLoad\browsers)"
