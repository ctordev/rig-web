"""Fake-mode fixtures: the single source of truth for RIG_WEB_FAKE=1.

server/strata.py (the model list) and server/collectors/strata.py (the
engine snapshot) used to carry their own copy of the fake model list and
had to be kept in sync by hand — a rename on one side silently made the
model list and the dashboard contradict each other. Both import from here
now, and the smoke tests read the ids from the same place, so the fake
data changes in exactly one file.

This module must stay dependency-free (no config, no strata): the smoke
tests import it before anything can bind config.DATA_DIR, and both
consumers import it at module load.
"""

# Built-in fallback list for fake mode on a machine without the Strata dir.
# Starter names here are placeholders; the real list comes from run-*.sh.
_FAKE_MODELS = [
    {"id": "qwen4-35b-a3b-ud-q4_k_xl-p16-256k",
     "name": "Qwen4-35B-A3B 256K, 16 slots",
     "starter": "run-qwen4-256k-p16.sh", "config": "strata-qwen4-256k-p16.json",
     "context": 262144, "parallel": 16},
    {"id": "qwen4-35b-a3b-ud-q4_k_xl-p8-512k",
     "name": "Qwen4-35B-A3B 512K, 8 slots",
     "starter": "run-qwen4-512k-p8.sh", "config": "strata-qwen4-512k-p8.json",
     "context": 524288, "parallel": 8},
    {"id": "qwen4-35b-a3b-ud-q4_k_xl-p4",
     "name": "Qwen4-35B-A3B 1M, 4 slots",
     "starter": "run-qwen4-1m-p4.sh", "config": "strata-qwen4-1m-p4.json",
     "context": 1048576, "parallel": 4},
    {"id": "swift-1.5-iq3_s",
     "name": "Swift 1.5 IQ3_S",
     "starter": "run-swift-1.5-iq3_s.sh", "config": "strata-swift-1.5-iq3_s.json",
     "context": 262144, "parallel": 1},
    {"id": "qwen3.8-flash-next-unsloth-ud-q4_k_xl",
     "name": "Qwen3.8-Flash-Next UD Q4_K_XL, 4 slots",
     "starter": "run-qwen3.8-flash-next-unsloth.sh",
     "config": "strata-qwen3.8-flash-next-unsloth.json",
     "context": 262144, "parallel": 4},
]

# The model the fake engine reports as loaded (collectors/strata.py::_fake
# puts engine.up=true with exactly this model) and the model list marks as
# running — both sides read it from here, so they cannot contradict.
_FAKE_CURRENT = "qwen4-35b-a3b-ud-q4_k_xl-p16-256k"


def fake_current() -> dict:
    """The _FAKE_MODELS entry fake mode reports as the running model."""
    for item in _FAKE_MODELS:
        if item["id"] == _FAKE_CURRENT:
            return item
    return _FAKE_MODELS[0]
