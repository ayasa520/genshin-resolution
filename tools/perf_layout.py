"""Rebuild or verify the literal-free LZ4 command streams from an original 7.3 block."""

import argparse
from array import array
from collections import defaultdict
from hashlib import sha256
from pathlib import Path
import mmap
import struct

from android_perf import ROW_HEADER, pack_pixels

BLOCK = 131072
ASSETS = Path(__file__).resolve().parents[1] / "app/src/main/assets"
ANCHOR = bytes.fromhex("39 65 cc 8e 39 65 60 8e 08 00 02 14 00 13 e0 14 00 17 e0 14 00")
HISTORY, EDIT_START, EDIT_BYTES = 28113, 28113 + 33, 6619
DEFAULTS = ((1620, 840), (1620, 840), (1520, 840), (1440, 720), (1620, 840),
            (1520, 840), (1920, 1080), (1920, 1080), (1920, 1080))


def decode(source):
    """Locate the invariant lower grades, then follow tokens to the last literal run."""
    with source.open("rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as data:
        anchor = data.find(ANCHOR)
        if anchor < HISTORY or data.find(ANCHOR, anchor + 1) != -1:
            raise ValueError("Expected one 7.3 renderResolution marker")
        packet = data[anchor - HISTORY:anchor - HISTORY + BLOCK]
    # Temporarily allow the entire LZ4 history. The actual prefix size follows
    # from the final run and changes when the block is repacked.
    raw = list(range(-65535, 0))
    commands = []
    pos = 0
    first = None

    def length(n):
        nonlocal pos
        if n == 15:
            while True:
                extra = packet[pos]
                pos += 1
                n += extra
                if extra != 255:
                    break
        return n

    while pos < len(packet):
        start, decoded = pos, len(raw)
        if start == EDIT_START:
            first = decoded + 18
        token = packet[pos]
        pos += 1
        literals = length(token >> 4)
        raw.extend(packet[pos:pos + literals])
        pos += literals
        if first is not None and decoded >= first + 63790 + 20:
            if token != 0x50 or pos > len(packet):
                raise ValueError("Unexpected last literal run")
            commands.append((start, decoded, (literals, 0, 0)))
            shift = len(raw) - BLOCK
            if not 0 <= shift <= 65535 or min(raw[shift:]) < shift - 65535:
                raise ValueError("Reference outside the LZ4 block")
            return raw[shift:], [(p, q - shift, seq) for p, q, seq in commands], pos
        distance, = struct.unpack_from("<H", packet, pos)
        pos += 2
        if not distance:
            raise ValueError("Invalid LZ4 distance")
        match = length(token & 15) + 4
        if len(raw) + match > 65535 + BLOCK:
            raise ValueError("Invalid LZ4 length")
        for _ in range(match):
            raw.append(raw[-distance])
        commands.append((start, decoded, (literals, distance, match)))
    raise ValueError("Missing end of 7.3 block")


def top_offsets(raw):
    data = bytes(max(0, n) for n in raw)
    prefix = b"".join(ROW_HEADER + pack_pixels([w, h] * 2)
                      for w, h in [(972, 540), (1080, 540), (1280, 640)])
    result = []
    pos = data.find(prefix)
    while pos != -1:
        pos += len(prefix)
        while data[pos:pos + 4] == ROW_HEADER:
            pos += 20
        result.append(pos - 16)
        pos = data.find(prefix, pos)
    return result


def longest_matches(values, start):
    # Use 16-bit symbols so arbitrary width/height bytes can never match constants.
    size = len(values)
    buf = array("h", values).tobytes()
    previous = defaultdict(list)
    lengths, distances = [0] * size, [0] * size
    # LZ4 requires a final literal run of at least five bytes, and matches
    # cannot start in the final eleven bytes of a block.
    for p in range(size - 11):
        candidates = previous[buf[2 * p:2 * p + 8]]
        if p >= start:
            best, distance = lengths[p - 1] - 1, distances[p - 1]
            if best < 4:
                best = distance = 0
            for q in reversed(candidates):
                if p - q > 65535 or p + best == size - 5:
                    break
                if values[p + best] != values[q + best]:
                    continue
                if buf[2 * p:2 * (p + best)] != buf[2 * q:2 * (q + best)]:
                    continue
                distance = p - q
                best = max(best, 4)
                while p + best < size - 5 and values[p + best] == values[q + best]:
                    best += 1
            lengths[p], distances[p] = best, distance
        candidates.append(p)
    return lengths, distances


def extra(n):
    """Number of LZ4 length extension bytes for a nibble value."""
    return (n + 240) // 255


def plan(values, start):
    size = len(values)
    lengths, distances = longest_matches(values, start)
    cost = [float("inf")] * (size + 1)
    literal_end, matches = [0] * size, [0] * size
    # Dynamic programming from the end. Keep only non-dominated next match
    # starts. A later start with a higher cost can never beat an earlier one.
    candidates = [(size, size + 1)]
    for p in range(size - 5, start - 1, -1):
        if lengths[p] >= 4:
            # All lengths in one range have the same extension cost.
            best = float("inf")
            end = p + lengths[p] + 1
            for lo in range(p + 19, end, 255):
                hi = min(lo + 255, end)
                tail = min(cost[lo:hi])
                if tail + extra(lo - p - 4) < best:
                    best = tail + extra(lo - p - 4)
                    matches[p] = cost.index(tail, lo, hi) - p
            hi = min(p + 19, end)
            tail = min(cost[p + 4:hi])
            if tail < best:
                best = tail
                matches[p] = cost.index(tail, p + 4, hi) - p
            price = p + 3 + best  # token and two-byte distance
            while candidates and candidates[-1][1] >= price:
                candidates.pop()
            candidates.append((p, price))
        cost[p], literal_end[p] = min((price - p + extra(k - p), k) for k, price in candidates)
    return cost, literal_end, distances, matches


def fit(values, commands, packet_size, first_row):
    size = len(values)
    start = max(i for i, n in enumerate(values) if n < 0) + 1
    costs, ends, distances, matches = plan(values, start)
    for index in range(len(commands) - 1, -1, -1):
        offset, decoded, _ = commands[index]
        if not start <= decoded <= first_row - 8:
            continue
        spare = packet_size - offset - costs[decoded]
        if spare < 0:
            continue
        result = []
        p = decoded
        while p < size:
            k = ends[p]
            if k == size:
                result.append((size - p, 0, 0))
                break
            result.append((k - p, distances[k], matches[k]))
            p = k + matches[k]
        # Fill any spare space by shortening a match and emitting the removed
        # bytes as literals at the next token. Never pad a compressed block.
        for i in range(len(result) - 1):
            if not spare:
                break
            n, d, m = result[i]
            n2, d2, m2 = result[i + 1]
            for cut in range(min(spare + 1, m - 4), 0, -1):
                delta = cut + extra(n2 + cut) - extra(n2) + extra(m - cut - 4) - extra(m - 4)
                if 0 < delta <= spare:
                    result[i] = (n, d, m - cut)
                    result[i + 1] = (n2 + cut, d2, m2)
                    spare -= delta
                    break
        if not spare:
            return offset, decoded, result, [c[2] for c in commands[index:]]
    raise ValueError("No exact-length LZ4 layout for this block")


def encode(decoded, commands, values, tail, encoded_bytes=EDIT_BYTES, decoded_bytes=18 + 30525):
    """Serialize tokens and replay all references against the symbolic block."""
    def extension(n):
        if n < 15:
            return b""
        count, last = divmod(n - 15, 255)
        return bytes([255]) * count + bytes([last])

    buf = bytearray()
    output = values[:decoded]
    literals = 0
    for count, distance, match in commands:
        if len(output) == decoded + decoded_bytes:
            break
        buf.append((min(count, 15) << 4) | (min(match - 4, 15) if match else 0))
        buf.extend(extension(count))
        literals += count
        output.extend(values[len(output):len(output) + count])
        if match:
            buf.extend(struct.pack("<H", distance))
            buf.extend(extension(match - 4))
            for _ in range(match):
                output.append(output[-distance])
    if len(buf) + literals != encoded_bytes or len(output) != decoded + decoded_bytes:
        raise ValueError("No matching boundary for the editable LZ4 sequences")
    # Replay the suffix and verify the second copy, including symbolic dimensions.
    for expected, (literal_bytes, distance, match) in tail:
        if len(output) != expected:
            raise ValueError("Wrong decoded length at the preserved suffix")
        output.extend(literal_bytes)
        for _ in range(match):
            output.append(output[-distance])
    if output != values:
        raise ValueError("LZ4 layout failed symbolic replay")
    return bytes(buf)


def frame_layouts(raw, commands, first):
    """Add the Android menu entry while preserving the size of both conditional profiles."""
    start, end = 24033, 28014
    at = first - 10172
    profile = bytes(raw[at:at + 282])
    second = at + 61534
    if profile != bytes(raw[second:second + 282]) or profile[262:266] != bytes.fromhex("ca27770e"):
        raise ValueError("Unexpected targetFrameRate profiles")
    # Replace enable45Frame in the two dictionaries with shorter keys. The new
    # weight, label and target use the same encoding as the iOS 120 FPS entry.
    h = bytes.fromhex
    enabled = (profile[:84] + h("8692 e6d61d59") + profile[99:133]
               + h("6b") + profile[134:153] + h("ce8fd407")
               + h("de") + profile[154:173] + h("f4103a2184")
               + profile[173:213] + h("6949 c4d3720c7b53251795") + profile[228:262]
               + h("cb") + profile[263:282] + h("c76c0986"))
    values = raw.copy()
    for pos in (at, second):
        values[pos:pos + len(profile)] = enabled

    # End at a common token boundary. Fit through the last literal run, then
    # attach the original match so the following token remains in place.
    index = next(i for i, (p, _, _) in enumerate(commands) if p >= end)
    _, q, (count, distance, match) = commands[index - 1]
    offset, decoded, edited, defaults = fit(values[:q + count], commands[:index],
                                            end - 2 - extra(match - 4), at + 84)
    if (offset, decoded, commands[index][:2]) != (start, at + 67, (end, at + 9755)):
        raise ValueError("Unexpected frame-rate LZ4 boundaries")
    edited[-1] = (edited[-1][0], distance, match)

    def layout(stream, data):
        tail = []
        for p, q, (n, d, m) in commands[index:]:
            # Later matches still need to copy the same original bytes.
            source = q + n - d
            if m and data[source:source + m] != data[q + n:q + n + m]:
                if not EDIT_START <= p < 35747:
                    raise ValueError("Unexpected reference to the frame-rate table")
                for shift in (4, 5, 9):
                    if data[source - shift:source - shift + m] == data[q + n:q + n + m]:
                        d += shift
                        break
            tail.append((q, (raw[q:q + n], d, m)))
        return encode(decoded, stream, data, tail, end - start, commands[index][1] - decoded)

    return {"android-fps-7.3.layout": layout(edited, values),
            "android-fps-7.3-default.layout": layout(defaults, raw)}


def layouts(source):
    raw, commands, size = decode(source)
    name = "android-perf-7.3"
    rows = top_offsets(raw)
    print(f"{source}: {len(rows)} rows at {rows}")
    if len(rows) != 2 * len(DEFAULTS):
        raise ValueError("Unexpected renderResolution table count")
    for pos, dims in zip(rows, DEFAULTS * 2):
        if raw[pos:pos + 16] != list(pack_pixels(dims * 2)):
            raise ValueError("Expected the original 7.3 highest grades, use an unmodified block")
    # Eight distinct symbols for width and height are repeated twice per row.
    # This makes one layout work for all pairs, including non-aligned sizes.
    symbols = raw.copy()
    for pos in rows:
        symbols[pos:pos + 16] = list(range(256, 264)) * 2
    start, decoded, edited, defaults = fit(symbols, commands, size, rows[0])
    if start != EDIT_START or decoded != rows[0] - 18:
        raise ValueError("Unexpected start of the editable LZ4 sequences")
    tail = [(q, (raw[q:q + n], d, m)) for p, q, (n, d, m) in commands if p >= start + EDIT_BYTES]
    return {
        name + ".layout": encode(decoded, edited, symbols, tail),
        name + "-default.layout": encode(decoded, defaults, raw, tail),
        **frame_layouts(raw, commands, rows[0]),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path, help="Original 24230448.blk")
    parser.add_argument("--output", type=Path, help="Write to this directory instead of checking app assets")
    args = parser.parse_args()
    try:
        for name, content in layouts(args.archive).items():
            if args.output:
                args.output.mkdir(parents=True, exist_ok=True)
                with (args.output / name).open("xb") as f:
                    f.write(content)
            elif (ASSETS / name).read_bytes() != content:
                raise ValueError(f"Different layout: {name}")
            print(name, sha256(content).hexdigest())
    except (OSError, ValueError, IndexError, OverflowError, StopIteration, struct.error) as exc:
        parser.exit(1, f"{exc}\n")


if __name__ == "__main__":
    main()
