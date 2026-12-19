# Запуск «Садка» на Windows.
#   .\scripts\run.ps1                 — сервер на всех интерфейсах, порт 8000
#   .\scripts\run.ps1 -Port 8080      — другой порт
#   .\scripts\run.ps1 -LocalOnly      — только localhost (без доступа с телефона)
param(
    [int]$Port = 8000,
    [switch]$LocalOnly
)
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$venvPython = Join-Path $root ".venv\Scripts\python.exe"

if (-not (Test-Path $venvPython)) {
    Write-Host "Создаю виртуальное окружение и устанавливаю зависимости…"
    py -m venv (Join-Path $root ".venv")
    & $venvPython -m pip install --upgrade pip
    & $venvPython -m pip install -r (Join-Path $root "requirements.txt")
}

$bind = if ($LocalOnly) { "127.0.0.1" } else { "0.0.0.0" }
$lan = (Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
    Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' } |
    Select-Object -First 1).IPAddress
Write-Host ""
Write-Host "  Садок запускается:"
Write-Host "    на этом компьютере:  http://localhost:$Port"
if ($lan -and -not $LocalOnly) {
    Write-Host "    с телефона по Wi-Fi: http://${lan}:$Port  (установите как приложение: «Добавить на главный экран»)"
    Write-Host "    Если телефон не открывает страницу — разрешите Python в брандмауэре Windows для частных сетей."
}
Write-Host ""

Push-Location (Join-Path $root "backend")
try {
    & $venvPython -m uvicorn app.main:app --host $bind --port $Port --workers 1
} finally {
    Pop-Location
}
