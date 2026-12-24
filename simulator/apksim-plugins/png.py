"""Reads the 8-bit RGB and RGBA PNGs that apksim writes, for the plugins' checks."""
import struct
import zlib


def read(path):
    """(width, height, at), where at(x, y) is that pixel's (red, green, blue)."""
    data = open(path, "rb").read()
    width, height, depth, kind = struct.unpack(">IIBB", data[16:26])
    if depth != 8 or kind not in (2, 6):
        raise ValueError(f"{path}: depth {depth}, color type {kind}")
    size = {2: 3, 6: 4}[kind]
    body, offset = b"", 8
    while offset < len(data):
        length, name = struct.unpack(">I4s", data[offset : offset + 8])
        if name == b"IDAT":
            body += data[offset + 8 : offset + 8 + length]
        offset += length + 12
    raw, stride = zlib.decompress(body), width * size
    rows, above = [], bytearray(stride)
    for y in range(height):
        start = y * (stride + 1)
        how, row = raw[start], bytearray(raw[start + 1 : start + 1 + stride])
        for i in range(stride if how else 0):
            left = row[i - size] if i >= size else 0
            up, corner = above[i], above[i - size] if i >= size else 0
            if how == 1:
                add = left
            elif how == 2:
                add = up
            elif how == 3:
                add = (left + up) // 2
            else:
                p = left + up - corner
                add = min((abs(p - left), 0, left), (abs(p - up), 1, up), (abs(p - corner), 2, corner))[2]
            row[i] = (row[i] + add) & 255
        rows.append(row)
        above = row
    return width, height, lambda x, y: tuple(rows[y][x * size : x * size + 3])
