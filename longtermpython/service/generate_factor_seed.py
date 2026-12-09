"""Generate a reviewable DM seed SQL from the bundled historical factor CSV.

Usage: python longtermpython/service/generate_factor_seed.py SOURCE.csv OUTPUT.sql
The output is a migration artifact, not executed by the application.
"""

from __future__ import annotations

import csv
import sys
from datetime import date
from pathlib import Path

FIELDS = ("A25", "A31", "A64", "A33", "A53", "C3", "A52")


def generate(source: Path, destination: Path) -> int:
    lines = ["-- Review and execute only after creating LTP_CLIMATE_FACTOR_MONTH.\n"]
    with source.open(encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        if not {"time", *FIELDS}.issubset(reader.fieldnames or []):
            raise ValueError("source is missing a required factor")
        seen = set()
        for row in reader:
            month = date.fromisoformat(row["time"])
            if month.day != 1 or month in seen:
                raise ValueError(f"invalid or repeated month: {month}")
            seen.add(month)
            values = [str(float(row[name])) for name in FIELDS]
            lines.append(
                "INSERT INTO LTP_CLIMATE_FACTOR_MONTH "
                "(STATION_ID,FACTOR_MONTH,A25,A31,A64,A33,A53,C3,A52,REMARK) "
                f"VALUES ('murong',TO_DATE('{month:%Y-%m-%d}','YYYY-MM-DD'),"
                + ",".join(values) + ",'原始模型历史因子导入');\n"
            )
    lines.append("COMMIT;\n")
    destination.write_text("".join(lines), encoding="utf-8")
    return len(seen)


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit("usage: generate_factor_seed.py SOURCE.csv OUTPUT.sql")
    print(f"generated {generate(Path(sys.argv[1]), Path(sys.argv[2]))} months")
