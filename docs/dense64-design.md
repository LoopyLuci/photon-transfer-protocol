# Dense64 tile design

This records the Dense64 tile format and the decisions behind each version. The code is `core/src/cgg.rs`.

## Status

- **Version 3** is the format `encode_tile` writes and `decode_tile` reads. It is in PR "Dense64 header v3 (centre rows, 32 check bytes)".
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

**Where it sits:** the 99 cells start at the first data cell of the centre row (row 32 of 64), so they fill rows 32–33. The body fills the other data cells in order, before and after the header.

## Version 3 body

Unchanged from version 2. The body is a whole number of 255-byte Reed–Solomon codewords with 64 check bytes each (`DEFAULT_BODY_PARITY`, marked provisional in the code), interleaved byte by byte.

- Usable body bytes: (4064 − 99) × 6 / 8 = 2973. Eleven codewords need 2805, so the slack is **168 bytes**.
- Payload capacity: 11 × (255 − 64) = **2101 bytes**, the same as version 2.

## Decisions

### 1. Header in the centre rows, not the top

Version 2 put the header in the first 78 data cells, which are rows 0–1, the outer ring. The device replay measured header cells wrong at 8.1%, against 2.4% for body cells. Rows 0–9 are the worst rows (4–16% wrong in the replay), and rows 17–56 are about 0–2%.

The centre rows are the safest place, so the header moves there.

### 2. 32 check bytes for the header (tolerance 16 bytes)

Version 2 had 16 check bytes, which correct 8 bytes. With rows 0–1 at up to 16%, the replay had 4–8 bad header bytes per read frame, and the limit was 8.

The header grows from 58 to 74 bytes, which is 99 cells instead of 78: +21 cells. The body slack of 168 bytes absorbs that, so capacity does not change. Thirty-two check bytes give a tolerance of 16, which is a margin over the worst measured case.

### 3. Version byte 3, magic unchanged

The version byte goes from 2 to 3. The magic stays `CGG`.

A version 2 reader does not find a version 3 tile's header at all, because the header has moved. It fails with `not a CGG tile`, which is what the test below shows. The version byte is the check a version 3 reader makes on the header it finds, so a version 2 header can never be misread as version 3.

The magic is not changed because the placement change already makes old readers reject new tiles, and a changed magic would only repeat that check.

### 4. No version 2 read path

The decision was to keep a version 2 read path only if version 2 tiles exist in use. None are known, so the version 2 decoder is removed. The golden checks are the round-trip tests, updated to version 3 (the repository holds no stored tile digests).

### 5. Classifier reads the header first

`decode_tile_classified` reads the version 3 header cells first, from the centre rows. Only if they are not a version 3 header does it read the version 1 header. The body is read only once the version is known. A tile in the wrong orientation therefore costs one header, not a full tile read.

## Validation on the PC

### Edge-heavy noise

Each data cell is replaced with a random glyph with a chance that depends on its row:

- rows 0–9: 16% at row 0, falling linearly to 4% at row 9;
- rows 10–63: 1.5%.

The profile is multiplied by a scale factor. Scale 1.0 is the profile above; the chance that a replaced glyph equals the original (1/64) is not removed, so the wrong-cell rate is slightly below the nominal figure.

200 tiles per setting, the same seed and the same payloads for both versions, decoded with `decode_tile`. `header-unreadable` means the header could not be decoded; `body-unrepairable` means the header was read but the body could not be corrected.

| Scale | Version 2 (main) read | Version 3 read | Version 3 body failures | Version 2 corrupted header cells per tile | Version 3 corrupted header cells per tile |
|---|---|---|---|---|---|
| 1.0 | 7 / 200 | **200 / 200** | 0 | 12.2 | 1.6 |
| 1.5 | 0 / 200 | 196 / 200 | 4 | 18.7 | 2.1 |
| 2.0 | 0 / 200 | 141 / 200 | 59 | 24.4 | 3.1 |
| 3.0 | 0 / 200 | 0 / 200 | 200 | 36.8 | 4.2 |

At scale 1.0 nearly every version 2 tile failed on the header. Version 3 reads the same tiles, because its header takes about one wrong cell per tile where version 2 took twelve.

### Cross-version

| Tile | Version 2 reader | Version 3 reader |
|---|---|---|
| Version 2 tile | reads 2101 bytes | `not a CGG tile` |
| Version 3 tile | `not a CGG tile` | reads 2101 bytes |

Both readers were built from their own tree and run on tiles written by each; the table is the result.

### Tests

- The `cgg` unit tests (27) pass. They include the round trip at several body check byte counts, a 14-cell run of bad header cells (repaired), the header starting in the centre row, a version 2 tile refused, and an unknown version refused.
- `cargo fmt --check`, `cargo clippy --all-targets --all-features -- -D warnings` and `cargo test --all-features` pass.

## Open

- **The body is the next limit.** At twice the profile, 59 of 200 tiles fail on the body. `DEFAULT_BODY_PARITY` is provisional and needs its own decision.
- **The noise is cell-level, not optical.** It substitutes whole glyphs; a camera blurs and shifts them. The device is the real test.
- **Device acceptance** needs a version 3 tile, because version 2 tiles no longer read.
