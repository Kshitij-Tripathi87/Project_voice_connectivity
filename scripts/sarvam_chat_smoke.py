"""One real Sarvam chat-completion smoke test.

Install: python -m pip install sarvamai
Put SARVAM_API_KEY=... in the repository-root .env file.
This script loads only that variable, makes exactly one API request,
and never prints the key.
"""

import os
import sys
from pathlib import Path


def load_local_key() -> str | None:
    # Keep this dependency-free: read only the one expected key from .env.
    env_file = Path(__file__).resolve().parents[1] / ".env"
    if env_file.is_file():
        for raw_line in env_file.read_text(encoding="utf-8").splitlines():
            line = raw_line.strip()
            if line.startswith("SARVAM_API_KEY="):
                value = line.partition("=")[2].strip().strip("\\"").strip("'")
                if value and not os.environ.get("SARVAM_API_KEY"):
                    os.environ["SARVAM_API_KEY"] = value
                break
    return os.environ.get("SARVAM_API_KEY")


def main() -> int:
    api_key = load_local_key()
    if not api_key:
        print(
            "SARVAM_API_KEY is missing. Add it to the repository-root .env "
            "file, then rerun this script.",
            file=sys.stderr,
        )
        return 2

    # Import only after confirming that a real key is present.
    from sarvamai import SarvamAI

    client = SarvamAI(api_subscription_key=api_key)
    response = client.chat.completions_v2(
        model="sarvam-105b-conversations",
        messages=[
            {
                "role": "user",
                "content": "Reply with a short greeting in English and Hindi.",
            }
        ],
    )
    print(response.choices[0].message.content)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
