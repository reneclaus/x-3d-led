"""SPARSE_ECC_V1 temporal LED codec matching Kotlin `:core` bit-for-bit."""

from __future__ import annotations

from dataclasses import dataclass

CALIBRATION_PREAMBLE: tuple[int, ...] = (
    0,
    1,
    0,
    1,
    1,
    1,
    1,
    0,
    1,
    0,
    1,
    1,
    0,
    0,
    1,
    0,
    0,
    0,
    1,
    1,
    0,
    1,
    1,
    0,
)
CALIBRATION_SLOT_DURATION_MS: int = 75

CODEWORD_MASK: int = 0x1555
DATA_BIT_POSITIONS_1BASED: tuple[int, ...] = (3, 5, 6, 7, 9, 10, 11, 12)
PARITY_POSITIONS_1BASED: tuple[int, ...] = (1, 2, 4, 8)


@dataclass(frozen=True)
class CodecConfig:
    type: str = "SPARSE_ECC_V1"
    slot_duration_ms: int = 120
    code_length: int = 16
    group_count: int = 4
    calibration_slot_duration_ms: int = CALIBRATION_SLOT_DURATION_MS
    calibration_slot_count: int = len(CALIBRATION_PREAMBLE)


def encode_13_8(local_index: int) -> int:
    """Encodes `local_index` (0..255) into a 13-bit extended Hamming codeword XOR 0x1555."""
    if not 0 <= local_index <= 255:
        raise ValueError(f"local_index must be in 0..255, got {local_index}")

    bits = [0] * 13  # 0-based indices corresponding to 1-based positions 1..13
    for bit_idx, pos1 in enumerate(DATA_BIT_POSITIONS_1BASED):
        bits[pos1 - 1] = (local_index >> bit_idx) & 1

    for p1 in PARITY_POSITIONS_1BASED:
        parity = 0
        for pos1 in range(1, 13):
            if pos1 != p1 and (pos1 & p1) != 0:
                parity ^= bits[pos1 - 1]
        bits[p1 - 1] = parity

    overall = 0
    for pos0 in range(12):
        overall ^= bits[pos0]
    bits[12] = overall

    word = 0
    for idx, b in enumerate(bits):
        word |= (b & 1) << idx
    return word ^ CODEWORD_MASK


CODEBOOK_13_8: tuple[int, ...] = tuple(encode_13_8(i) for i in range(256))


def decode_13_8(
    received_word: int,
    erasure_mask: int = 0,
) -> tuple[int | None, int]:
    """
    Decodes a 13-bit received word with optional erasure mask (1 = uncertain/erased bit).
    Returns `(local_index, hamming_distance)` if uniquely decoded within `d <= 1`,
    otherwise `(None, min_dist)`.
    """
    best_idx: int | None = None
    best_dist = 99
    tie = False
    valid_mask = (~erasure_mask) & 0x1FFF

    for idx, cw in enumerate(CODEBOOK_13_8):
        diff = (received_word ^ cw) & valid_mask
        dist = diff.bit_count()
        if dist < best_dist:
            best_dist = dist
            best_idx = idx
            tie = False
        elif dist == best_dist:
            tie = True

    if best_idx is not None and not tie and best_dist <= 1 and erasure_mask.bit_count() <= 2:
        return best_idx, best_dist
    return None, best_dist


def led_slot_state(
    led_index: int,
    slot_in_cycle: int,
    active_group: int,
    group_count: int = 4,
) -> bool:
    """Returns True if `led_index` is ON during `slot_in_cycle` (0..15) for `active_group`."""
    if not 0 <= slot_in_cycle < 16:
        raise ValueError(f"slot_in_cycle must be 0..15, got {slot_in_cycle}")
    if slot_in_cycle == 0:
        return False  # BLANK
    if led_index % group_count != active_group:
        return False
    if slot_in_cycle in (1, 15):
        return True  # ANCHOR_START / ANCHOR_END
    local_index = led_index // group_count
    word = CODEBOOK_13_8[local_index]
    return bool((word >> (slot_in_cycle - 2)) & 1)


def full_cycle_pattern(
    led_count: int,
    active_group: int,
    slot_in_cycle: int,
    group_count: int = 4,
) -> list[bool]:
    """Returns ON/OFF boolean vector of length `led_count` for the given group & slot."""
    return [led_slot_state(i, slot_in_cycle, active_group, group_count) for i in range(led_count)]
