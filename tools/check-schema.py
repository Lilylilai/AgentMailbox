"""Independent shape and canonical digest check for the shared examples (requires jsonschema)."""
import hashlib
import json
from pathlib import Path

from jsonschema import Draft202012Validator, FormatChecker

root = Path(__file__).resolve().parents[1] / "contracts"
schema = json.loads((root / "print-envelope-v1.schema.json").read_text(encoding="utf-8"))
Draft202012Validator.check_schema(schema)
validator = Draft202012Validator(schema, format_checker=FormatChecker())
for name in ("valid", "boundary", "over-budget", "bad-hash", "invalid", "future"):
    value = json.loads((root / "examples" / f"{name}.json").read_text(encoding="utf-8"))
    valid = validator.is_valid(value)
    if valid != (name not in {"invalid", "future"}):
        raise ValueError(name, list(validator.iter_errors(value)))
    expected = value.pop("content_hash")
    value.pop("signature", None)
    canonical = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    matches = hashlib.sha256(canonical.encode("utf-8")).hexdigest() == expected
    if matches != (name != "bad-hash"):
        raise ValueError(name, "unexpected hash result")
    print(f"{name}: schema={valid}, digest_match={matches}")

for role in ("heading","paragraph","verse","salutation","closing","signature","date","divider","spacer","sticker"):
    obj=json.loads((root/"examples"/"valid.json").read_text())
    b={"type":role}
    if role=="verse": b["lines"]=["一","","二"]
    elif role=="sticker": b.update(size="L",asset_id="cat",slot="center")
    elif role not in ("divider","spacer"): b["text"]="信"
    obj["blocks"]=[b]
    assert validator.is_valid(obj)
    for size in ["compact","standard","large","display",16,1.5,-2,None,"12pt","16px","3mm","font:16px"]:
        b["text_size"]=size
        allowed=role not in ("divider","spacer","sticker") and (
            size in ("compact","standard","large") or size=="display" and role=="heading")
        assert validator.is_valid(obj)==allowed,(role,size)
    del b["text_size"]
    b["size"]="L"
    assert validator.is_valid(obj)==(role=="sticker")
print("PASS v1 typography schema matrix")
