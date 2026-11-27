"""Environment configuration for the Vault App API.

The API is a companion service of the Telegram audiobook bot: it reads the
bot's database (the SAME MongoDB instance in production) and never writes to
the bot's own collections - except minting 24h stream links, which uses the
bot's own ``stream_links`` collection with the bot's own schema.

Environment variables
=====================
DATABASE_URL      mongodb://… (the bot's database; required in production)
DATABASE_NAME     database name (default: audiobook_vault)
SQLITE_DB_PATH    local fallback (the bot's .sqlite3 file) when DATABASE_URL
                  is empty - handy for local development
BOT_BASE_URL      public base url of the Telegram bot (its webhook), used to
                  build the /stream?id=… audio urls
BOT_TOKEN         bot token - optional, enables Telegram-thumbnail covers
PUBLIC_BASE_URL   public base url of THIS service (https://your-vps-host).
                  Used to build the /stream?id=… audio urls handed to the app.
                  Leave empty and the service derives it from each request's
                  Host header (works out of the box on Voroa/Render).
CORS_ORIGINS      comma-separated allowed origins (default: *)
PORT              listen port (default: 8000; Render sets this)
"""
from __future__ import annotations

import os
from dataclasses import dataclass, field


def _env(name: str, default: str = "") -> str:
    return (os.environ.get(name) or default).strip()


def _env_int(name: str, default: int) -> int:
    raw = _env(name)
    try:
        return int(raw) if raw else default
    except ValueError:
        return default


@dataclass(frozen=True)
class Settings:
    database_url: str = field(default_factory=lambda: _env("DATABASE_URL") or _env("MONGO_URI"))
    database_name: str = field(default_factory=lambda: _env("DATABASE_NAME") or "audiobook_vault")
    sqlite_db_path: str = field(
        default_factory=lambda: _env("SQLITE_DB_PATH") or _env("DB_PATH") or "data/vault.sqlite3"
    )
    bot_base_url: str = field(default_factory=lambda: _env("BOT_BASE_URL").rstrip("/"))
    public_base_url: str = field(default_factory=lambda: _env("PUBLIC_BASE_URL").rstrip("/"))
    bot_token: str = field(default_factory=lambda: _env("BOT_TOKEN"))
    port: int = field(default_factory=lambda: _env_int("PORT", 8000))
    cors_origins: tuple[str, ...] = field(
        default_factory=lambda: tuple(
            o.strip() for o in _env("CORS_ORIGINS", "*").split(",") if o.strip()
        )
    )

    @property
    def backend(self) -> str:
        """``mongodb`` when DATABASE_URL is a Mongo uri, else ``sqlite``."""
        url = self.database_url.lower()
        return "mongodb" if url.startswith(("mongodb://", "mongodb+srv://")) else "sqlite"

    @property
    def stream_base(self) -> str:
        """The public base of the bot's /stream endpoint (may be empty in tests)."""
        return self.bot_base_url


def load_settings() -> Settings:
    return Settings()
