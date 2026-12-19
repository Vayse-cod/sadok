#!/usr/bin/env bash
# Запуск «Садка» на Linux/macOS: ./scripts/run.sh [порт]
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PORT="${1:-8000}"
PY="$ROOT/.venv/bin/python"

if [ ! -x "$PY" ]; then
  echo "Создаю виртуальное окружение и устанавливаю зависимости…"
  python3 -m venv "$ROOT/.venv"
  "$PY" -m pip install --upgrade pip
  "$PY" -m pip install -r "$ROOT/requirements.txt"
fi

cd "$ROOT/backend"
echo "Садок: http://localhost:$PORT (с телефона в той же Wi-Fi: http://<IP-сервера>:$PORT)"
exec "$PY" -m uvicorn app.main:app --host 0.0.0.0 --port "$PORT" --workers 1
