"""Validate actual PostgreSQL responses against the existing pinned summary contract."""
from pathlib import Path
from validate_summary_schema import ROOT, validator, validate_file

required = {'page-load', 'single-term', 'and', 'or', 'mixed', 'focused', 'empty', 'suppressed'}
directory = ROOT / 'target/postgres-contract'
missing = required - {p.stem for p in directory.glob('*.json')}
if missing:
    raise SystemExit('Missing PostgreSQL integration outputs: ' + ', '.join(sorted(missing)))
check = validator(ROOT / 'scripts/legacy-summary.yaml', 'SummaryResponse')
for name in sorted(required):
    validate_file(check, directory / (name + '.json'))

# Allow backend-neutral response models and class-first projection.
source = ROOT / (
    "src/main/java/gov/nih/nhlbi/bdc/dataportal/cohortbuilder/postgres"
)

allowed_summary_types = {
    "SummaryModels",
    "SummaryRows",
    "ClassFirstSummary",
}

for path in source.glob("*.java"):
    for line in path.read_text(encoding="utf-8").splitlines():
        statement = line.strip()
        if not statement.startswith("import "):
            continue

        imported = statement.removeprefix("import ").removeprefix("static ")
        imported = imported.rstrip(";").strip()

        if "cohortbuilder." not in imported:
            continue

        forbidden = ".search." in imported

        if ".summary." in imported:
            summary_type = imported.split(".summary.", 1)[1].split(".", 1)[0]
            forbidden = forbidden or summary_type not in allowed_summary_types

        if forbidden:
            raise SystemExit(
                f"Unexpected backend coupling: {path.name}: {statement}"
            )

print("PASS PostgreSQL response contract and backend isolation")
