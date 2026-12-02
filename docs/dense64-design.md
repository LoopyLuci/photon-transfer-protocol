# Dense64 tile design

This records the Dense64 tile format and the decisions behind each version. The code is `core/src/cgg.rs`.

## Status

- **Version 3** is the format `encode_tile` writes and `decode_tile` reads. It is in LoopyLuci/photon-transfer-protocol#6.
- **Version 2** tiles are no longer read. A v3 reader refuses them with `not a CGG tile`. No version 2 tiles are known to be in use.
- **Version 1** tiles still decode.
- **Device acceptance is pending.** The owner photographs a version 3 test tile on the Kindle (G8S1KT06151202JN) and the decoded payload's SHA-256 is compared. This has not happened yet.

## The tile

- 64 × 64 cells of 16 px. Each cell carries one symbol of 6 bits (Dense64): 16 shapes × 4 colours.
- Four solid 2 × 2 fiducials at the corners, with the white margin cells beside them, make 32 reserved cells.
- That leaves 4064 data cells, which are filled in row order.

## Version 3 header

42 bytes, protected by a Reed–Solomon code with **32 check bytes**:

| Field | Bytes |
|---|---|
| Magic `CGG` | 3 |
| Version `3` | 1 |
| Mode (0 = Dense64) | 1 |
| Body check bytes per codeword | 1 |
| Payload length, little endian | 4 |
| SHA-256 of the payload | 32 |

The codeword is 74 bytes: 592 bits, which take 99 cells at 6 bits, the last cell padded by 2 bits. The header decoder corrects up to 16 wrong bytes, and takes the least certain bytes as erasures when that is not enough.

**Where it sits:** the 99 cells start at the first data cell of the centre row (row 32 of 64), so they fill rows 32–33. The body fills the other data cells in order, after the unused cells and around the header.

## Version 3 body

The body is a whole number of 255-byte Reed–Solomon codewords with `DEFAULT_BODY_PARITY` = 64 check bytes each, interleaved byte by byte: stream byte *s* belongs to codeword *s* mod 11.

- Data cells: 4064. The header takes 99, which leaves 3965.
- One codeword is 255 bytes at 6 bits per cell, which is exactly 340 cells. Eleven codewords take 3740 cells.
- The other **225 cells are unused**. They come first in data order, so they are the top rows (rows 0–3), and the body starts below them (decision 6).
- Payload capacity: 11 × (255 − 64) = **2101 bytes**, the same as version 2.

## Decisions

### 1. Header in the centre rows, not the top

Version 2 put the header in the first 78 data cells, which are rows 0–1, the outer ring. The device replay measured header cells wrong at 8.1%, against 2.4% for body cells. Rows 0–9 are the worst rows (4–16% wrong in the replay), and rows 17–56 are about 0–2%.

The centre rows are the safest place, so the header moves there.

### 2. 32 check bytes for the header (tolerance 16 bytes)

Version 2 had 16 check bytes, which correct 8 bytes. With rows 0–1 at up to 16%, the replay had 4–8 bad header bytes per read frame, and the limit was 8.

The header grows from 58 to 74 bytes, which is 99 cells instead of 78: +21 cells. The cells left over after the whole codewords absorb that, so capacity does not change. Thirty-two check bytes give a tolerance of 16, which is a margin over the worst measured case.

### 3. Version byte 3, magic unchanged

The version byte goes from 2 to 3. The magic stays `CGG`.

A version 2 reader does not find a version 3 tile's header at all, because the header has moved. It fails with `not a CGG tile`, which is what the test below shows. The version byte is the check a version 3 reader makes on the header it finds, so a version 2 header can never be misread as version 3.

The magic is not changed because the placement change already makes old readers reject new tiles, and a changed magic would only repeat that check.

### 4. No version 2 read path

The decision was to keep a version 2 read path only if version 2 tiles exist in use. None are known, so the version 2 decoder is removed. The golden checks are the round-trip tests, updated to version 3 (the repository holds no stored tile digests).

### 5. Classifier reads the header first

`decode_tile_classified` reads the version 3 header cells first, from the centre rows. Only if they are not a version 3 header does it read the version 1 header. The body is read only once the version is known. A tile in the wrong orientation therefore costs one header, not a full tile read.

### 6. The unused cells go in the top rows

The body is a whole number of codewords, so 225 data cells are left over. They go first in data order, which puts them in rows 0–3, and the body starts below them. Before this change the leftover cells were at the end of the tile, in rows 60–63.

The reason is where the errors are. On the device frames the body rows with the most wrong cells were rows 1–4 (9–18% wrong). Rows 0–9 held 54% of the wrong body bytes from 14% of the body cells. Unused cells carry no data, so an error in them costs nothing. Moving them to the worst rows puts the body's errors where they do no harm.

### 7. Body check bytes stay at 64

`DEFAULT_BODY_PARITY` is final at 64. On the device frames the worst codeword had 16 wrong bytes, against a limit of 32 for 64 check bytes: a margin of 2×. Decision 6 widens that margin, because the top rows now carry no data. At twice the noise profile the new layout reads 199 of 200 tiles, against 141 of 200 before decision 6.

### 8. No edge-aware interleaving

Interleaving codewords across rows would not help. Each row is 48 body bytes, and the byte interleave already spreads each row over all 11 codewords, so one row adds at most 3 wrong bytes to any codeword. The spread across codewords is narrow: on the device frames it ran from 2 to 16 wrong bytes, with a mean of 9.2. The body's problem is the total error load in the top rows, which decision 6 addresses.

## Validation on the PC

### Edge-heavy noise

Each data cell is replaced with a random glyph with a chance that depends on its row:

- rows 0–9: 16% at row 0, falling linearly to 4% at row 9;
- rows 10–63: 1.5%.

The profile is multiplied by a scale factor. Scale 1.0 is the profile above; the chance that a replaced glyph equals the original (1/64) is not removed, so the wrong-cell rate is slightly below the nominal figure.

200 tiles per setting, seed 12345, the same payloads and the same corrupted cells for every version, decoded with `decode_tile`. `header-unreadable` means the header could not be decoded; `body-unrepairable` means the header was read but the body could not be corrected.

Three layouts are compared:
- **Version 2 (main):** header at rows 0–1, no unused cells.
- **Version 3, previous (`0fee0ee`):** header at the centre rows, the 225 leftover cells at the end of the tile.
- **Version 3, this change:** header at the centre rows, the 225 unused cells at the top (rows 0–3).

The previous layout, run at the same seed, reproduces the earlier table exactly, so the comparison is like for like.

| Scale | Version 2 (main) read | Version 3, previous read | Version 3, this change read |
|---|---|---|---|
| 1.0 | 7 / 200 (193 header failures) | 200 / 200 | **200 / 200** |
| 1.5 | 0 / 200 | 196 / 200 (4 body failures) | **200 / 200** |
| 2.0 | 0 / 200 | 141 / 200 (59 body failures) | **199 / 200** (1 body failure) |
| 3.0 | 0 / 200 | 0 / 200 (200 body failures) | **49 / 200** (151 body failures) |

Corrupted header cells per tile: version 2 12.2, 18.7, 24.4 and 36.8 at the four scales; version 3 1.6, 2.1, 3.1 and 4.2 in both version 3 layouts, since the header did not change.

At scale 1.0 nearly every version 2 tile failed on the header. Version 3 reads the same tiles, because its header takes about one wrong cell per tile where version 2 took twelve. Moving the unused cells to the top cut the body failures at 2.0 from 59 to 1, and at 3.0 from 200 to 151.

### Cross-version

| Tile | Version 2 reader | Version 3 reader |
|---|---|---|
| Version 2 tile | reads 2101 bytes | `not a CGG tile` |
| Version 3 tile (this change) | `not a CGG tile` | reads 2101 bytes |
| Version 3 tile (previous, `0fee0ee`) | — | `damaged beyond repair` |

Both readers were built from their own tree and run on tiles written by each. The last row is the earlier test tile, which this change replaces: its header is at the same place, but its body is laid out differently, so it is refused.

### Tests

- The `cgg` unit tests (28) pass. They include the round trip at several body check byte counts, a 14-cell run of bad header cells (repaired), the header starting in the centre row, the unused cells in the top rows with their content ignored, a version 2 tile refused, and an unknown version refused.
- `cargo fmt --check`, `cargo clippy --all-targets --all-features -- -D warnings` and `cargo test --all-features` pass. The full core suite has 88 library tests passing.

## Open

- **The noise is cell-level, not optical.** It substitutes whole glyphs; a camera blurs and shifts them. The device is the real test.
- **Device acceptance** needs a version 3 tile, because version 2 tiles no longer read. The tile was regenerated for this layout; the version 3 tile from before this change does not decode with it and is replaced.
