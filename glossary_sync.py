"""Keep the DeepL account glossary in step with the runtime dictionary.

The dictionary carries the glossary (table deepl_glossary, name in metadata). An account that
already holds an app glossary gets the new one when the dictionary's glossary name changes, so
terms added to the dictionary reach DeepL without a new app build.
"""

from __future__ import annotations

from pathlib import Path
import sqlite3

from deepl_translate import GLOSSARY_NAME_PREFIX, create_glossary, delete_glossary, list_glossaries


def read_runtime_glossary(runtime_path: Path) -> tuple[str, list[tuple[str, str]]] | None:
    """(name, entries) from the runtime dictionary, or None for a dictionary made before it carried one."""
    if not runtime_path.is_file():
        return None
    connection = sqlite3.connect(runtime_path.resolve().as_uri() + "?mode=ro", uri=True)
    try:
        row = connection.execute("SELECT value FROM metadata WHERE key='deepl_glossary_name'").fetchone()
        if row is None:
            return None
        entries = connection.execute("SELECT source_zh,translation_ko FROM deepl_glossary ORDER BY position").fetchall()
    except sqlite3.OperationalError:
        return None
    finally:
        connection.close()
    return (str(row[0]), [(str(source), str(target)) for source, target in entries]) if entries else None


def sync_account_glossary(
    auth_key: str, runtime_path: Path, create_when_absent: bool,
) -> tuple[tuple[str, str] | None, str]:
    """((glossary id, name) to translate with, or None, message).

    Without an app glossary on the account nothing is uploaded unless create_when_absent, and
    translation keeps protecting the dictionary's terms itself. A new glossary replaces the old
    ones only after it exists, so a failed upload leaves the account as it was.
    Raises OSError when the account cannot be read and RuntimeError when the upload fails.
    """
    existing = list_glossaries(auth_key, GLOSSARY_NAME_PREFIX, "ZH", "KO")
    ready = [item for item in existing if item.get("ready")]
    wanted = read_runtime_glossary(runtime_path)
    if wanted is None:
        # An older dictionary: use what the account has, as earlier app versions did.
        if not ready:
            return None, "계정에 앱 용어집이 없습니다"
        newest = max(ready, key=lambda item: str(item.get("creation_time", "")))
        return (str(newest["glossary_id"]), str(newest.get("name", ""))), f"계정 용어집 사용: {newest.get('name', '')}"
    name, entries = wanted
    current = [item for item in ready if item.get("name") == name]
    if current:
        newest = max(current, key=lambda item: str(item.get("creation_time", "")))
        return (str(newest["glossary_id"]), name), f"이미 등록되어 있습니다: {name} (용어 {len(entries):,}개)"
    if not existing and not create_when_absent:
        return None, "계정에 앱 용어집이 없습니다"
    created = create_glossary(auth_key, name, "ZH", "KO", entries)
    failed = 0
    for item in existing:
        try:
            delete_glossary(auth_key, str(item["glossary_id"]))
        except RuntimeError:
            failed += 1
    count = int(created.get("entry_count") or len(entries))
    message = f"용어집 등록 완료: {name} (용어 {count:,}개)."
    if failed:
        message += f" 이전 용어집 {failed}개는 지우지 못했지만, 새 용어집이 사용됩니다."
    return (str(created["glossary_id"]), name), message
