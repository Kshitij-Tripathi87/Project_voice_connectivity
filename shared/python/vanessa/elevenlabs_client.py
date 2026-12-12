"""Server-side ElevenLabs client for Vanessa."""

import os
from pathlib import Path

from dotenv import load_dotenv


def create_elevenlabs_client():
    """Load the project secret and create a client without making an API call."""
    project_root = Path(__file__).resolve().parents[3]
    load_dotenv(project_root / ".env", override=False)
    if not os.getenv("ELEVENLABS_API_KEY"):
        raise RuntimeError("ELEVENLABS_API_KEY is missing from the environment or project .env")

    from elevenlabs.client import ElevenLabs

    return ElevenLabs()
