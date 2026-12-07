"""Export endpoint inventories using disposable state; do not touch a live pairing store."""
import json
import os
import tempfile
from pathlib import Path


def main():
    root = Path(__file__).parent.parent
    destination = root.parent / "docs/api/generated"
    destination.mkdir(parents=True, exist_ok=True)
    artifacts_dir = root / "test_artifacts"
    artifacts_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="api-export-", dir=artifacts_dir) as temporary:
        os.environ["AI_GALLERY_DATA_DIR"] = temporary
        os.environ["AI_GALLERY_SKIP_VENV"] = "1"
        from ai_gallery_pc import server
        for name, application in (("phone", server.sync_app), ("pc", server.ui_app)):
            target = destination / f"{name}.openapi.json"
            target.write_text(json.dumps(application.openapi(), indent=2), encoding="utf-8")
            print(target)


if __name__ == "__main__":
    main()
