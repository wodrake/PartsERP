"""Create private local configuration for Docker Compose."""
import os
import secrets
from pathlib import Path

root = Path(__file__).resolve().parents[1]
template = root / ".env.example"
os.umask(0o077)
with (root / ".env").open("x", encoding="utf-8") as settings:
    for line in template.read_text(encoding="utf-8").splitlines():
        if line.rstrip("=") in {"AG_ADMIN", "PARTS_TOOL_SECRET", "PARTS_DB_PASSWORD", "PARTS_PG_PASSWORD"}:
            settings.write(line + secrets.token_hex(24) + "\n")
        else:
            settings.write(line + "\n")
print("Created .env. Set AG_UPSTREAM_DEEPSEEK there before starting Compose.")
