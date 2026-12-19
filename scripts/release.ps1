# Выпуск нового релиза Android-приложения «Садок» — так же, как в PhotoAlbum:
# обновление собирается, публикуется в GitHub Releases (тег vX.Y, ассет Sadok-X.Y.apk, заметки «Что нового»),
# а приложения на телефонах получают его из GitHub: при запуске появляется диалог «Доступно обновление …»
# с кнопкой «Скачать и установить» (и в Настройках → Обновления приложения).
#
# Что делает скрипт (режим по умолчанию):
#   1. Поднимает версию в android\gradle.properties (SADOK_VERSION_NAME = X.Y, SADOK_VERSION_CODE + 1).
#   2. Прогоняет JVM-тесты и собирает подписанный release APK (android\gradlew.bat).
#   3. Копирует APK в dist\Sadok-X.Y.apk, считает размер и SHA-256.
#   4. Формирует заметки релиза: заголовок, «Что нового», блок APK (файл, размер, SHA-256, пакет, версия, Android), «Установка».
#   5. Коммитит изменения, ставит аннотированный тег vX.Y, отправляет коммит и тег в GitHub.
#   6. Создаёт GitHub Release «Садок X.Y» с ассетом Sadok-X.Y.apk и заметками, помечает его как latest.
#
# Пример:
#   .\scripts\release.ps1 -Version 1.2 -Title "Полив и уведомления" -Notes "• Добавлено …`n• Исправлено …"
#
# Режим -Actions (если в репозиторий добавлен workflow из docs\ci\release.yml и у gh есть scope workflow):
#   скрипт только коммитит, ставит тег и отправляет его; сборку и публикацию делает GitHub Actions.
#
# Требования: git, gh (GitHub CLI, авторизован), JDK 17 + Android SDK (для локальной сборки).
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [string]$Title = "Обновление приложения",
    [string]$Notes = "",
    [switch]$Actions
)
$ErrorActionPreference = "Stop"
if ($Version -notmatch '^\d+\.\d+(\.\d+)?$') { throw "Версия должна быть в формате X.Y (например, 1.2) или X.Y.Z" }
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
Set-Location $root
$utf8 = [Text.UTF8Encoding]::new($false)

# 1. Версия
$gp = Join-Path $root "android\gradle.properties"
$text = [IO.File]::ReadAllText($gp, [Text.Encoding]::UTF8)
$m = [regex]::Match($text, '(?m)^SADOK_VERSION_CODE=(\d+)\s*$')
if (-not $m.Success) { throw "В android\gradle.properties не найден SADOK_VERSION_CODE" }
$code = [int]$m.Groups[1].Value + 1
$text = [regex]::Replace($text, '(?m)^SADOK_VERSION_NAME=.*$', "SADOK_VERSION_NAME=$Version")
$text = [regex]::Replace($text, '(?m)^SADOK_VERSION_CODE=.*$', "SADOK_VERSION_CODE=$code")
[IO.File]::WriteAllText($gp, $text, $utf8)
Write-Host "Версия: $Version (versionCode $code)"

$tag = "v$Version"
$apkName = "Sadok-$Version.apk"
$distDir = Join-Path $root "dist"
$apkPath = Join-Path $distDir $apkName
$bodyFile = Join-Path ([IO.Path]::GetTempPath()) "sadok-release-$Version.md"
if (-not $Notes) { $Notes = "• Сборка $Version" }

function New-ReleaseBody {
    param([string]$ApkLine)
    $lines = @(
        "# Садок $Version — $Title",
        "",
        "## Что нового",
        $Notes.Trim(),
        "",
        "## APK",
        $ApkLine,
        "- Пакет: ``ru.sadok.app``, версия $Version ($code), Android 8.0+ (minSdk 26, target 35).",
        "- Обновление поверх предыдущей версии устанавливается с сохранением данных: приложение само предложит обновиться при запуске (или Настройки → Обновления приложения).",
        "",
        "## Установка",
        "Скачайте ``$apkName`` из ассетов релиза или обновитесь из приложения (Настройки → Обновления приложения; предложение появляется при запуске)."
    )
    return ($lines -join "`n") + "`n"
}

# 2. Сборка (если не -Actions)
if (-not $Actions) {
    # Синхронизация ассетов (frontend -> assets/web, JSON библиотеки -> .jsonz (gzip) + index.json)
    $syncScript = Join-Path $root "scripts\sync_assets.py"
    $venvPy = Join-Path $root ".venv\Scripts\python.exe"
    if ((Test-Path $venvPy) -and (Test-Path $syncScript)) {
        & $venvPy $syncScript
        if ($LASTEXITCODE -ne 0) { throw "Синхронизация ассетов завершилась с ошибкой" }
        & $venvPy $syncScript --check
        if ($LASTEXITCODE -ne 0) { throw "Ассеты не в синхроне: scripts\sync_assets.py --check" }
    } else {
        Write-Host "Предупреждение: .venv или scripts\sync_assets.py не найдены — проверьте синхронность ассетов вручную."
    }
    Push-Location (Join-Path $root "android")
    try {
        & .\gradlew.bat :app:testDebugUnitTest :app:assembleRelease --console=plain
        if ($LASTEXITCODE -ne 0) { throw "Сборка Android-приложения завершилась с ошибкой" }
    } finally {
        Pop-Location
    }
    New-Item -ItemType Directory -Force -Path $distDir | Out-Null
    Get-ChildItem $distDir -Filter "Sadok-*.apk" -ErrorAction SilentlyContinue | Remove-Item -Force
    Copy-Item (Join-Path $root "android\app\build\outputs\apk\release\app-release.apk") $apkPath -Force
    $size = (Get-Item $apkPath).Length
    $sha = (Get-FileHash $apkPath -Algorithm SHA256).Hash.ToLower()
    $sizeMib = [math]::Round($size / 1MB, 1).ToString([Globalization.CultureInfo]::InvariantCulture)
    $apkLine = "- Файл: ``$apkName`` (release, подпись v2; демо-ключ из ``android/keystore``)" + "`n" +
               "- Размер: $size байт (~$sizeMib МиБ)" + "`n" +
               "- SHA-256: ``$sha``"
    $body = New-ReleaseBody -ApkLine $apkLine
    [IO.File]::WriteAllText($bodyFile, $body, $utf8)
    Write-Host "APK готов: dist\$apkName ($size байт, SHA-256 $sha)"
} else {
    $body = New-ReleaseBody -ApkLine "- Файл: ``$apkName`` (собирается в GitHub Actions)"
    [IO.File]::WriteAllText($bodyFile, $body, $utf8)
}

# 3. Коммит и тег
# В PowerShell 5.1 предупреждения git в stderr (например, LF/CRLF) при ErrorActionPreference=Stop
# превращаются в исключение, поэтому для native-команд переключаемся на Continue и проверяем LASTEXITCODE.
$ErrorActionPreference = "Continue"
& git add -A
if ($LASTEXITCODE -ne 0) { throw "git add завершился с ошибкой" }
$dirty = & git status --porcelain
if ($dirty) {
    & git commit -q -m "Садок $Version — $Title"
    if ($LASTEXITCODE -ne 0) { throw "git commit завершился с ошибкой" }
} else {
    Write-Host "Нет изменений для коммита — ставлю тег на текущий HEAD."
}
if (& git tag --list $tag) { throw "Тег $tag уже существует" }
& git tag -a $tag -F $bodyFile
if ($LASTEXITCODE -ne 0) { throw "git tag завершился с ошибкой" }
& git push origin HEAD
if ($LASTEXITCODE -ne 0) { throw "git push HEAD завершился с ошибкой" }
& git push origin $tag
if ($LASTEXITCODE -ne 0) { throw "git push тега завершился с ошибкой" }

if ($Actions) {
    Write-Host "Тег $tag отправлен. Сборку и публикацию релиза выполнит GitHub Actions."
    exit 0
}

# 4. GitHub Release с APK-ассетом и заметками (его скачивает автообновление)
& gh release create $tag $apkPath --title "Садок $Version" --notes-file $bodyFile --latest
if ($LASTEXITCODE -ne 0) { throw "Не удалось создать GitHub Release" }
$repo = (& gh repo view --json nameWithOwner --jq .nameWithOwner)
Write-Host ""
Write-Host "Релиз опубликован: https://github.com/$repo/releases/tag/$tag"
Write-Host "Приложения на телефонах увидят обновление при следующем запуске (диалог «Доступно обновление …»)."
