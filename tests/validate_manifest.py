import json
import re
import uuid
from pathlib import Path
from urllib.parse import urlparse


def main():
    root = Path(__file__).resolve().parent.parent
    manifest = json.loads((root / "packageManifest.json").read_text(encoding="utf-8"))
    ids = set()
    for section, pattern in (("apps", "appVer"), ("drivers", "deviceVer")):
        for item in manifest[section]:
            identifier = uuid.UUID(item["id"])
            assert identifier not in ids, f"Duplicate ID: {identifier}"
            ids.add(identifier)
            filename = Path(urlparse(item["location"]).path).name
            source = (root / filename).read_text(encoding="utf-8")
            match = re.search(rf'String {pattern}\(\) \{{ "([^"]+)" \}}', source)
            assert match and match.group(1) == item["version"], f"Version mismatch: {filename}"
    print("Manifest component versions and IDs validated")


if __name__ == "__main__":
    main()
