"""Tests for SPARSE_ECC_V1 codec."""

from sim.codec import (
    CALIBRATION_PREAMBLE,
    CODEBOOK_13_8,
    decode_13_8,
    encode_13_8,
    full_cycle_pattern,
    led_slot_state,
)


def test_codebook_minimum_hamming_distance_is_4():
    assert len(CODEBOOK_13_8) == 256
    assert len(set(CODEBOOK_13_8)) == 256
    for cw in CODEBOOK_13_8:
        assert cw != 0, "Codeword must not be all-zero"
        assert cw != 0x1FFF, "Codeword must not be all-one"

    min_d = 99
    for i in range(256):
        for j in range(i + 1, 256):
            d = (CODEBOOK_13_8[i] ^ CODEBOOK_13_8[j]).bit_count()
            if d < min_d:
                min_d = d
    assert min_d == 4


def test_single_bit_correction_and_two_bit_rejection():
    for idx in (0, 1, 42, 127, 255):
        cw = encode_13_8(idx)
        decoded, dist = decode_13_8(cw)
        assert decoded == idx
        assert dist == 0

        # Flip any 1 bit -> still uniquely decodes to idx with distance 1
        for bit in range(13):
            corrupted = cw ^ (1 << bit)
            dec1, dist1 = decode_13_8(corrupted)
            assert dec1 == idx
            assert dist1 == 1

        # Flip 2 bits -> must NOT mis-decode to a wrong LED
        corrupted2 = cw ^ (1 << 0) ^ (1 << 5)
        dec2, _ = decode_13_8(corrupted2)
        assert dec2 is None


def test_erasure_decoding():
    cw = encode_13_8(137)
    # 2 erasures with known wrong values in erased positions should still decode uniquely
    erasure_mask = (1 << 2) | (1 << 9)
    corrupted = cw ^ erasure_mask
    dec, dist = decode_13_8(corrupted, erasure_mask=erasure_mask)
    assert dec == 137
    assert dist == 0


def test_interleaved_groups_and_anchors():
    # Slot 0 is BLANK
    assert not any(full_cycle_pattern(20, active_group=0, slot_in_cycle=0))
    # Slot 1 & 15 are ANCHORs for active group only
    for slot in (1, 15):
        pat = full_cycle_pattern(12, active_group=2, slot_in_cycle=slot)
        assert pat == [i % 4 == 2 for i in range(12)]
    # Neighboring LEDs never active simultaneously
    for slot in range(16):
        pat = full_cycle_pattern(16, active_group=1, slot_in_cycle=slot)
        for i in range(15):
            assert not (pat[i] and pat[i + 1])


def test_golden_vectors_for_kotlin_parity():
    # Golden vectors verified identically in Kotlin SparseEccCodecTest
    assert encode_13_8(0) == 0x1555
    assert len(CALIBRATION_PREAMBLE) == 24
    assert led_slot_state(0, slot_in_cycle=1, active_group=0) is True
    assert led_slot_state(1, slot_in_cycle=1, active_group=0) is False
