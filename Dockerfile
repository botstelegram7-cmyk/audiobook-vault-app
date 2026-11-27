# Vault App API - the companion backend of the Telegram audiobook bot.
#
# Reads the SAME database the bot uses (DATABASE_URL / DATABASE_NAME) and
# serves the Android app: catalog search, file details, 24h stream links,
# device bookmarks and cover resolution.  Audio bytes never pass through
# this container - the app streams straight from the bot's /stream url.
#
# Build & run:
#   docker build -t vault-app-api .
#   docker run -p 8000:8000 \
#     -e DATABASE_URL="mongodb://..." -e DATABASE_NAME="audiobook_vault" \
#     -e BOT_BASE_URL="https://your-bot.onrender.com" \
#     -e BOT_TOKEN="123456:ABC" vault-app-api
#
# Render: Runtime = Docker, Dockerfile = ./Dockerfile, then set the four
# environment variables above (the same values the bot already has).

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
HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
    CMD python -c "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:8000/healthz', timeout=4).status==200 else 1)"

CMD ["sh", "-c", "uvicorn app.main:app --host 0.0.0.0 --port ${PORT:-8000}"]
