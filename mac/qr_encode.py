"""Minimal pure-Python QR Code (Model 2, ECC M, byte mode) and PNG encoder."""

from __future__ import annotations

import struct
import zlib
from collections.abc import Callable, Iterator

# (total_cw, ec_per_block, g1_blocks, g1_data, g2_blocks, g2_data, align_centers, rem_bits)
_VERSION_SPECS: dict[int, tuple[int, int, int, int, int, int, tuple[int, ...], int]] = {
    1: (26, 10, 1, 16, 0, 0, (), 0),
    2: (44, 16, 1, 28, 0, 0, (6, 18), 7),
    3: (70, 26, 1, 44, 0, 0, (6, 22), 7),
    4: (100, 18, 2, 32, 0, 0, (6, 26), 7),
    5: (134, 24, 2, 43, 0, 0, (6, 30), 7),
    6: (172, 16, 4, 27, 0, 0, (6, 34), 7),
    7: (196, 18, 4, 31, 0, 0, (6, 22, 38), 0),
    8: (242, 22, 2, 38, 2, 39, (6, 24, 42), 0),
    9: (292, 22, 3, 36, 2, 37, (6, 26, 46), 0),
    10: (346, 26, 4, 43, 1, 44, (6, 28, 50), 0),
}

_MASK_FNS: tuple[Callable[[int, int], bool], ...] = (
    lambda r, c: (r + c) % 2 == 0,
    lambda r, _c: r % 2 == 0,
    lambda _r, c: c % 3 == 0,
    lambda r, c: (r + c) % 3 == 0,
    lambda r, c: (r // 2 + c // 3) % 2 == 0,
    lambda r, c: (r * c) % 2 + (r * c) % 3 == 0,
    lambda r, c: ((r * c) % 2 + (r * c) % 3) % 2 == 0,
    lambda r, c: ((r + c) % 2 + (r * c) % 3) % 2 == 0,
)


def _build_gf_tables() -> tuple[list[int], list[int]]:
    gf_exp = [0] * 512
    gf_log = [0] * 256
    val = 1
    for i in range(255):
        gf_exp[i] = val
        gf_log[val] = i
        val <<= 1
        if val & 0x100:
            val ^= 0x11D
    for i in range(255, 512):
        gf_exp[i] = gf_exp[i - 255]
    return gf_exp, gf_log


_GF_EXP, _GF_LOG = _build_gf_tables()


def _gf_mul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return _GF_EXP[_GF_LOG[a] + _GF_LOG[b]]


def _rs_generator(ec_len: int) -> list[int]:
    poly = [1]
    for i in range(ec_len):
        root = _GF_EXP[i]
        nxt = [0] * (len(poly) + 1)
        for j, coef in enumerate(poly):
            nxt[j] ^= coef
            nxt[j + 1] ^= _gf_mul(coef, root)
        poly = nxt
    return poly


def _rs_remainder(data: list[int], ec_len: int) -> list[int]:
    gen = _rs_generator(ec_len)
    rem = [*data, *([0] * ec_len)]
    for i in range(len(data)):
        factor = rem[i]
        if factor != 0:
            for j, coef in enumerate(gen):
                rem[i + j] ^= _gf_mul(coef, factor)
    return rem[len(data) :]


def _select_version(payload_len: int) -> int:
    for version, spec in _VERSION_SPECS.items():
        data_cw = spec[2] * spec[3] + spec[4] * spec[5]
        cc_bits = 8 if version < 10 else 16
        if 4 + cc_bits + payload_len * 8 <= data_cw * 8:
            return version
    raise ValueError(f"QR payload too long ({payload_len} bytes; max 213)")


def _append_bits(bits: list[int], value: int, width: int) -> None:
    for shift in range(width - 1, -1, -1):
        bits.append((value >> shift) & 1)


def _encode_data_codewords(payload: bytes, version: int) -> list[int]:
    spec = _VERSION_SPECS[version]
    data_cw = spec[2] * spec[3] + spec[4] * spec[5]
    cc_bits = 8 if version < 10 else 16
    bits: list[int] = []
    _append_bits(bits, 0b0100, 4)
    _append_bits(bits, len(payload), cc_bits)
    for byte in payload:
        _append_bits(bits, byte, 8)
    avail = data_cw * 8
    _append_bits(bits, 0, min(4, avail - len(bits)))
    while len(bits) % 8 != 0:
        bits.append(0)
    codewords = [
        int("".join(str(b) for b in bits[i : i + 8]), 2) for i in range(0, len(bits), 8)
    ]
    pad_bytes = (0xEC, 0x11)
    idx = 0
    while len(codewords) < data_cw:
        codewords.append(pad_bytes[idx % 2])
        idx += 1
    return codewords


def _interleave_codewords(data_cw: list[int], version: int) -> list[int]:
    _, ec_len, g1_n, g1_d, g2_n, g2_d, _, rem_bits = _VERSION_SPECS[version]
    blocks: list[list[int]] = []
    ec_blocks: list[list[int]] = []
    pos = 0
    for count, size in ((g1_n, g1_d), (g2_n, g2_d)):
        for _ in range(count):
            blk = data_cw[pos : pos + size]
            blocks.append(blk)
            ec_blocks.append(_rs_remainder(blk, ec_len))
            pos += size
    out_cw: list[int] = []
    for col in range(max(g1_d, g2_d)):
        for blk in blocks:
            if col < len(blk):
                out_cw.append(blk[col])
    for col in range(ec_len):
        for ec in ec_blocks:
            out_cw.append(ec[col])
    bits: list[int] = []
    for cw in out_cw:
        _append_bits(bits, cw, 8)
    bits.extend([0] * rem_bits)
    return bits


def _bch_code(data: int, gen: int, data_bits: int, total_bits: int) -> int:
    rem = data << (total_bits - data_bits)
    gen_deg = total_bits - data_bits
    for shift in range(data_bits - 1, -1, -1):
        if rem & (1 << (shift + gen_deg)):
            rem ^= gen << shift
    return (data << gen_deg) | rem


def _set_func(
    modules: list[list[bool]], is_func: list[list[bool]], row: int, col: int, dark: bool
) -> None:
    modules[row][col] = dark
    is_func[row][col] = True


def _draw_finder(
    modules: list[list[bool]], is_func: list[list[bool]], top: int, left: int, size: int
) -> None:
    for dr in range(-1, 8):
        for dc in range(-1, 8):
            r, c = top + dr, left + dc
            if 0 <= r < size and 0 <= c < size:
                dist = max(abs(dr - 3), abs(dc - 3))
                dark = dist in (0, 1, 3) and 0 <= dr <= 6 and 0 <= dc <= 6
                _set_func(modules, is_func, r, c, dark)


def _draw_alignment(
    modules: list[list[bool]], is_func: list[list[bool]], center_r: int, center_c: int
) -> None:
    for dr in range(-2, 3):
        for dc in range(-2, 3):
            dark = max(abs(dr), abs(dc)) != 1
            _set_func(modules, is_func, center_r + dr, center_c + dc, dark)


def _reserve_format_and_version(
    modules: list[list[bool]], is_func: list[list[bool]], version: int
) -> None:
    size = len(modules)
    _set_func(modules, is_func, size - 8, 8, True)
    for i in range(9):
        if i != 6:
            _set_func(modules, is_func, 8, i, False)
            _set_func(modules, is_func, i, 8, False)
    for i in range(8):
        _set_func(modules, is_func, 8, size - 1 - i, False)
        if i < 7:
            _set_func(modules, is_func, size - 1 - i, 8, False)
    if version < 7:
        return
    ver_bits = _bch_code(version, 0x1F25, 6, 18)
    for i in range(18):
        bit = bool((ver_bits >> i) & 1)
        a, b = size - 11 + (i % 3), i // 3
        _set_func(modules, is_func, a, b, bit)
        _set_func(modules, is_func, b, a, bit)


def _draw_function_patterns(version: int) -> tuple[list[list[bool]], list[list[bool]]]:
    size = 4 * version + 17
    modules = [[False] * size for _ in range(size)]
    is_func = [[False] * size for _ in range(size)]
    for top, left in ((0, 0), (0, size - 7), (size - 7, 0)):
        _draw_finder(modules, is_func, top, left, size)
    for i in range(8, size - 8):
        _set_func(modules, is_func, 6, i, i % 2 == 0)
        _set_func(modules, is_func, i, 6, i % 2 == 0)
    centers = _VERSION_SPECS[version][6]
    for r in centers:
        for c in centers:
            if not is_func[r][c]:
                _draw_alignment(modules, is_func, r, c)
    _reserve_format_and_version(modules, is_func, version)
    return modules, is_func


def _iter_col_pair(
    is_func: list[list[bool]], col: int, up: bool
) -> Iterator[tuple[int, int]]:
    size = len(is_func)
    rows = range(size - 1, -1, -1) if up else range(size)
    for row in rows:
        if not is_func[row][col]:
            yield row, col
        if not is_func[row][col - 1]:
            yield row, col - 1


def _iter_data_coords(is_func: list[list[bool]]) -> Iterator[tuple[int, int]]:
    size = len(is_func)
    up = True
    col = size - 1
    while col > 0:
        if col == 6:
            col -= 1
        yield from _iter_col_pair(is_func, col, up)
        up = not up
        col -= 2


def _place_data_bits(
    modules: list[list[bool]], is_func: list[list[bool]], bits: list[int]
) -> None:
    for (row, col), bit in zip(_iter_data_coords(is_func), bits):
        modules[row][col] = bool(bit)


def _apply_format_bits(modules: list[list[bool]], mask_id: int) -> None:
    size = len(modules)
    # ECC Level M indicator is 00 (0).
    fmt = _bch_code(mask_id, 0x537, 5, 15) ^ 0x5412
    for i in range(15):
        copy1_bit = bool((fmt >> (14 - i)) & 1)
        if i < 6:
            modules[8][i] = copy1_bit
        elif i < 8:
            modules[8][i + 1] = copy1_bit
        elif i == 8:
            modules[7][8] = copy1_bit
        else:
            modules[14 - i][8] = copy1_bit

        copy2_bit = bool((fmt >> i) & 1)
        if i < 8:
            modules[8][size - 1 - i] = copy2_bit
        else:
            modules[size - 15 + i][8] = copy2_bit


def _line_run_penalty(line: list[bool]) -> int:
    penalty = 0
    run = 1
    for i in range(1, len(line)):
        if line[i] == line[i - 1]:
            run += 1
        else:
            if run >= 5:
                penalty += 3 + (run - 5)
            run = 1
    if run >= 5:
        penalty += 3 + (run - 5)
    return penalty


def _finder_like_penalty(line: list[bool]) -> int:
    pat1 = [True, False, True, True, True, False, True, False, False, False, False]
    pat2 = [False, False, False, False, True, False, True, True, True, False, True]
    count = 0
    for i in range(len(line) - 10):
        seg = line[i : i + 11]
        if seg == pat1 or seg == pat2:
            count += 40
    return count


def _penalty_score(modules: list[list[bool]]) -> int:
    size = len(modules)
    score = 0
    dark = 0
    for r in range(size):
        row = modules[r]
        col = [modules[k][r] for k in range(size)]
        score += _line_run_penalty(row) + _line_run_penalty(col)
        score += _finder_like_penalty(row) + _finder_like_penalty(col)
        dark += sum(1 for cell in row if cell)
    for r in range(size - 1):
        for c in range(size - 1):
            val = modules[r][c]
            if val == modules[r][c + 1] == modules[r + 1][c] == modules[r + 1][c + 1]:
                score += 3
    percent = (dark * 100) / (size * size)
    return score + int(abs(percent - 50) / 5) * 10


def _with_mask(
    base: list[list[bool]], is_func: list[list[bool]], mask_id: int
) -> list[list[bool]]:
    size = len(base)
    fn = _MASK_FNS[mask_id]
    grid = [
        [base[r][c] ^ (not is_func[r][c] and fn(r, c)) for c in range(size)]
        for r in range(size)
    ]
    _apply_format_bits(grid, mask_id)
    return grid


def encode_qr_matrix(text: str) -> list[list[bool]]:
    """Encode UTF-8 text into a QR code boolean matrix (True = dark module)."""
    payload = text.encode("utf-8")
    version = _select_version(len(payload))
    data_cw = _encode_data_codewords(payload, version)
    bits = _interleave_codewords(data_cw, version)
    base, is_func = _draw_function_patterns(version)
    _place_data_bits(base, is_func, bits)
    best_grid: list[list[bool]] | None = None
    best_score = -1
    for mask_id in range(8):
        candidate = _with_mask(base, is_func, mask_id)
        score = _penalty_score(candidate)
        if best_grid is None or score < best_score:
            best_grid = candidate
            best_score = score
    if best_grid is None:
        raise RuntimeError("QR generation failed")
    return best_grid


def _png_chunk(tag: bytes, data: bytes) -> bytes:
    crc = zlib.crc32(tag + data) & 0xFFFFFFFF
    return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)


def render_qr_png_bytes(text: str, scale: int = 8, border: int = 4) -> bytes:
    """Render a QR code for `text` as a grayscale PNG byte string."""
    matrix = encode_qr_matrix(text)
    mod_size = len(matrix)
    img_size = (mod_size + border * 2) * scale
    white_row = b"\x00" + (b"\xff" * img_size)
    rows: list[bytes] = [white_row] * (border * scale)
    margin = b"\xff" * (border * scale)
    dark_px = b"\x00" * scale
    light_px = b"\xff" * scale
    for mod_row in matrix:
        scanline = b"\x00" + margin + b"".join(dark_px if m else light_px for m in mod_row) + margin
        rows.extend([scanline] * scale)
    rows.extend([white_row] * (border * scale))

    ihdr = struct.pack(">IIBBBBB", img_size, img_size, 8, 0, 0, 0, 0)
    idat = zlib.compress(b"".join(rows), level=6)
    return (
        b"\x89PNG\r\n\x1a\n"
        + _png_chunk(b"IHDR", ihdr)
        + _png_chunk(b"IDAT", idat)
        + _png_chunk(b"IEND", b"")
    )
