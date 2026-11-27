# Vault App API - the companion backend of the Telegram audiobook bot.
#
# Reads the SAME database the bot uses (DATABASE_URL / DATABASE_NAME) and
# serves the Android app: catalog search, file details, /stream audio
# (Range-capable proxy of the bot's stream), device bookmarks, covers and
# home-page shelves.  The app only ever talks to THIS one service.
#
# Build & run:
#   docker build -t vault-app-api .
#   docker run -p 8000:8000 \
#     -e DATABASE_URL="mongodb://..." -e DATABASE_NAME="audiobook_vault" \
#     -e BOT_BASE_URL="https://your-bot.example.com" vault-app-api
#
# Render / Voroa: build type = Dockerfile (this file, at the repo root),
# then set DATABASE_URL + BOT_BASE_URL (the same values the bot has).
# No bot token is required.

FROM python:3.12-slim AS base

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1

WORKDIR /app

COPY backend/requirements.txt ./
RUN pip install --no-cache-dir -r requirements.txt

COPY backend/app ./app

# non-root, like the bot
RUN useradd -m appuser && mkdir -p /app/data && chown -R appuser /app
USER appuser

EXPOSE 8000
# The port comes from the environment (Render/Voroa set PORT); default 8000.
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
    CMD python -c "import os,urllib.request,sys; p=os.environ.get('PORT','8000'); sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:%s/healthz' % p, timeout=4).status==200 else 1)"

CMD ["sh", "-c", "uvicorn app.main:app --host 0.0.0.0 --port ${PORT:-8000}"]
