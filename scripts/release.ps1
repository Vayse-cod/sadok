# Выпуск нового релиза Android-приложения «Садок» через GitHub Releases.
#
# Что делает скрипт (режим по умолчанию):
#   1. Поднимает версию в android\gradle.properties (SADOK_VERSION_NAME / SADOK_VERSION_CODE).
#   2. Прогоняет JVM-тесты и собирает подписанный release APK (android\gradlew.bat).
#   3. Копирует APK в dist\Sadok-<версия>.apk.
#   4. Коммитит изменения, ставит аннотированный тег v<версия> (текст тега = «Что нового»).
#   5. Отправляет коммит и тег в GitHub и создаёт GitHub Release с APK-ассетом.
# Установленные приложения при следующей проверке увидят новый релиз и предложат обновиться.
#
# Пример:
#   .\scripts\release.ps1 -Version 1.2.0 -Notes "Что нового:`n• Исправлена ошибка …`n• Добавлена …"
#
# Режим -Actions (если в репозиторий добавлен workflow docs\ci\release.yml и у gh есть scope workflow):
#   скрипт только коммитит, ставит тег и отправляет его в GitHub, а сборку и публикацию делает GitHub Actions.
#
# Требования: git, gh (GitHub CLI, авторизован), JDK 17 + Android SDK (для локальной сборки).
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [string]$Notes = "",
    [switch]$Actions
)
$ErrorActionPreference = "Stop"
if ($Version -notmatch '^\d+\.\d+\.\d+$') { throw "Версия должна быть в формате X.Y.Z, например 1.2.0" }
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
Set-Location $root

# 1. Версия
$gp = Join-Path $root "android\gradle.properties"
$text = [IO.File]::ReadAllText($gp, [Text.Encoding]::UTF8)
$m = [regex]::Match($text, '(?m)^SADOK_VERSION_CODE=(\d+)\s*$')
if (-not $m.Success) { throw "В android\gradle.properties не найден SADOK_VERSION_CODE" }
$code = [int]$m.Groups[1].Value + 1
$text = [regex]::Replace($text, '(?m)^SADOK_VERSION_NAME=.*$', "SADOK_VERSION_NAME=$Version")
$text = [regex]::Replace($text, '(?m)^SADOK_VERSION_CODE=.*$', "SADOK_VERSION_CODE=$code")
[IO.File]::WriteAllText($gp, $text, [Text.UTF8Encoding]::new($false))
Write-Host "Версия: $Version (versionCode $code)"
if (-not $Notes) { $Notes = "Садок $Version" }

# 2. Локальная сборка (если не -Actions)
$apkName = "Sadok-$Version.apk"
if (-not $Actions) {
    Push-Location (Join-Path $root "android")
    try {
        & .\gradlew.bat :app:testDebugUnitTest :app:assembleRelease --console=plain
        if ($LASTEXITCODE -ne 0) { throw "Сборка Android-приложения завершилась с ошибкой" }
    } finally {
        Pop-Location
    }
    New-Item -ItemType Directory -Force -Path (Join-Path $root "dist") | Out-Null
    Copy-Item (Join-Path $root "android\app\build\outputs\apk\release\app-release.apk") (Join-Path $root "dist\$apkName") -Force
    Write-Host "APK готов: dist\$apkName"
}

# 3. Коммит и тег
git add -A
$dirty = git status --porcelain
if ($dirty) {
    git commit -q -m "Release v$Version"
} else {
    Write-Host "Нет изменений для коммита — ставлю тег на текущий HEAD."
}
if (git tag --list "v$Version") { throw "Тег v$Version уже существует" }
git tag -a "v$Version" -m $Notes
git push origin HEAD
git push origin "v$Version"

if ($Actions) {
    Write-Host "Тег v$Version отправлен. Сборку и публикацию релиза выполнит GitHub Actions."
    exit 0
}

# 4. GitHub Release с APK-ассетом (его скачивает автообновление)
& gh release create "v$Version" "dist\$apkName" --title "Садок $Version" --notes $Notes --latest
if ($LASTEXITCODE -ne 0) { throw "Не удалось создать GitHub Release" }
$repo = (& gh repo view --json nameWithOwner --jq .nameWithOwner)
Write-Host ""
Write-Host "Релиз опубликован: https://github.com/$repo/releases/tag/v$Version"
Write-Host "Приложения на телефонах увидят обновление при следующей проверке (Настройки → Обновления приложения)."
