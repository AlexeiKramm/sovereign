#!/usr/bin/env python3
"""Raw-seam alignment probe (docs/work/raw-seam-context/).

Host-side estimate of how often a sentence start found in CLEANED text can be mapped back to a
position in the RAW ASR text with confidence. Mirrors the rule CHUNK-1 implements in Kotlin
(`RawSeamMapper`), so the two can be compared; it is a measurement, not the implementation.

Input: a dictation history export (`{"records": [{"rawText": ..., "cleanedText": ...}]}`), e.g.
the gitignored scratch/dictation_history.json. Transcript text is personal: never commit an input
file or paste its examples into a public doc.

    python3 -I tools/raw_seam_alignment_probe.py scratch/dictation_history.json [--examples N]
"""
import argparse
import difflib
import json
import re

# The confidence rule. Keep these equal to the Kotlin constants in RawSeamMapper.
ANCHOR_WINDOW = 3   # cleaned tokens examined on each side of the boundary
ANCHOR_MIN = 2      # of which at least this many must align to raw tokens
MAX_RAW_GAP = 6     # max raw tokens between the last aligned token before and the first after

SENTENCE_SPLIT = re.compile(r"(?<=[.!?…])\s+(?=\S)")
NUMBER_WORDS = set(
    "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen "
    "sixteen seventeen eighteen nineteen twenty thirty forty fifty sixty seventy eighty ninety "
    "hundred thousand million billion first second third fourth fifth sixth seventh eighth ninth "
    "tenth eleventh twelfth eighteenth twentieth thirtieth".split()
)


def tokens(text):
    return [t for t in re.split(r"[\s\-–—/]+", text) if t]


def norm(token):
    """Lowercase, punctuation stripped. Numbers (digits or number words) become None: they are never
    used as anchors, because "forty-five" and "45" cannot match token for token."""
    t = re.sub(r"[^\w']", "", token.lower())
    if not t or t in NUMBER_WORDS or re.fullmatch(r"\d+(st|nd|rd|th)?", t):
        return None
    return t


def map_boundary(c2r, cleaned_index, n_cleaned):
    """Raw token index where the sentence starting at cleaned_index begins, or None (fall back)."""
    before = [c2r[j] for j in range(max(0, cleaned_index - ANCHOR_WINDOW), cleaned_index) if j in c2r]
    after = [c2r[j] for j in range(cleaned_index, min(n_cleaned, cleaned_index + ANCHOR_WINDOW)) if j in c2r]
    if len(before) < ANCHOR_MIN or len(after) < ANCHOR_MIN:
        return None
    if after[0] <= before[-1] or after[0] - before[-1] > MAX_RAW_GAP:
        return None
    # Raw words between the two anchors (usually fillers) go to the re-cleaned window.
    return before[-1] + 1


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("history")
    ap.add_argument("--examples", type=int, default=0, help="print N mapped examples (local use only)")
    args = ap.parse_args()

    records = json.load(open(args.history, encoding="utf-8"))["records"]
    total = mapped = 0
    shown = 0
    for rec in records:
        raw, cleaned = rec.get("rawText", ""), rec.get("cleanedText", "")
        if not raw or not cleaned:
            continue
        raw_tokens = tokens(raw)
        raw_norm = [norm(t) for t in raw_tokens]
        cleaned_tokens, starts = [], []
        for sentence in SENTENCE_SPLIT.split(cleaned.strip()):
            starts.append(len(cleaned_tokens))
            cleaned_tokens += tokens(sentence)
        cleaned_norm = [norm(t) for t in cleaned_tokens]

        # Numbers become unique placeholders so they never match each other.
        a = [t if t is not None else f"\0r{i}" for i, t in enumerate(raw_norm)]
        b = [t if t is not None else f"\0c{i}" for i, t in enumerate(cleaned_norm)]
        c2r = {}
        for block in difflib.SequenceMatcher(None, a, b, autojunk=False).get_matching_blocks():
            for k in range(block.size):
                c2r[block.b + k] = block.a + k

        for c in starts[1:]:
            total += 1
            r = map_boundary(c2r, c, len(cleaned_tokens))
            if r is not None:
                mapped += 1
                if shown < args.examples:
                    shown += 1
                    print(f"  cleaned: {' '.join(cleaned_tokens[c:c + 8])!r}")
                    print(f"  raw    : {' '.join(raw_tokens[r:r + 10])!r}\n")

    if total == 0:
        print("no sentence boundaries found")
        return
    print(f"records: {len(records)}  sentence boundaries: {total}  "
          f"mapped: {mapped} ({mapped / total:.0%})  fallback: {total - mapped}")


if __name__ == "__main__":
    main()
