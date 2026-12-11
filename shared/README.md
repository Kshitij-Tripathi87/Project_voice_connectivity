# Project Vanessa — shared library

Shared contracts and deterministic enforcement code used by every Vanessa client
(Android phone + PC companion). Spec source: `Project_Vanessa_Engineering_Baseline_v0.2.0.pdf`.

## Layout

- `shared/schemas/` — versioned JSON Schemas: tool manifest, task envelope, result envelope
- `shared/python/vanessa/policy/` — the deterministic policy engine (VAN-POL-001)
- `tests/` — unit + contract tests (pytest)

## Policy engine guarantees (tested)

- Risk classes R0–R3; R2/R3 always require exact-action approval
- Contextual risk may only be raised, never lowered
- Hard denials: passwords/OTPs/secrets, secure-screen bypass, policy modification,
  unbounded destructive system commands (terminal; no rephrase bypass)
- Path containment: targets must stay inside granted roots; `..` traversal rejected
- Approval digest binds tool id/version, scopes, arguments, target, destination, amount

## Run tests

```powershell
python -m venv .venv
.venv\Scripts\activate
pip install pydantic pytest jsonschema
$env:PYTHONPATH = 'shared/python'
python -m pytest tests/ -q
```
