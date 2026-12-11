"""One real Sarvam chat-completion smoke test.

Install: python -m pip install sarvamai
Set SARVAM_API_KEY in the process environment before running.
This script makes exactly one API request and never prints the key.
"""

import os
import sys

from sarvamai import SarvamAI


def main() -> int:
    api_key = os.environ.get("SARVAM_API_KEY")
    if not api_key:
        print(
            "SARVAM_API_KEY is not set. Add it to your local .env, "
            "export it into this process environment, then rerun.",
            file=sys.stderr,
        )
        return 2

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
