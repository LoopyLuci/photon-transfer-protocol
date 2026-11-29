//! Reed–Solomon error correction over GF(256), used to protect the cells of a
//! CGG tile. One misread cell can corrupt a byte, and a tile fails its digest
//! check if any byte is wrong, so each codeword carries check bytes that let a
//! decoder repair a few bad ones.
//!
//! A codeword is `data` followed by `parity` check bytes. Up to `parity / 2`
//! bad bytes in a codeword are repaired. Codewords shorter than 255 bytes are
//! allowed, so a short header can be protected on its own.

/// Primitive polynomial x^8 + x^4 + x^3 + x^2 + 1, the usual choice for GF(256).
const PRIMITIVE: u16 = 0x11D;

/// Powers of the generator α (`EXP`, indexed by power) and discrete logs
/// (`LOG`, indexed by element).
const EXP_LOG: ([u8; 512], [u8; 256]) = build_tables();

const fn build_tables() -> ([u8; 512], [u8; 256]) {
    let mut exp = [0u8; 512];
    let mut log = [0u8; 256];
    let mut x: u16 = 1;
    let mut i = 0;
    while i < 255 {
        exp[i] = x as u8;
        log[x as usize] = i as u8;
        x <<= 1;
        if x & 0x100 != 0 {
            x ^= PRIMITIVE;
        }
        i += 1;
    }
    // Repeat the cycle so a product's exponent needs no reduction.
    let mut i = 255;
    while i < 512 {
        exp[i] = exp[i - 255];
        i += 1;
    }
    (exp, log)
}

/// α raised to `power`.
fn exp(power: usize) -> u8 {
    EXP_LOG.0[power % 255]
}

fn mul(a: u8, b: u8) -> u8 {
    if a == 0 || b == 0 {
        0
    } else {
        let sum = usize::from(EXP_LOG.1[usize::from(a)]) + usize::from(EXP_LOG.1[usize::from(b)]);
        EXP_LOG.0[sum]
    }
}

/// Multiplicative inverse of a non-zero element.
fn inv(a: u8) -> u8 {
    EXP_LOG.0[255 - usize::from(EXP_LOG.1[usize::from(a)])]
}

/// Evaluates a polynomial whose first coefficient is the highest power.
fn eval_high_first(poly: &[u8], x: u8) -> u8 {
    poly.iter().fold(0, |acc, &c| mul(acc, x) ^ c)
}

/// Evaluates a polynomial whose first coefficient is the constant term.
fn eval_low_first(poly: &[u8], x: u8) -> u8 {
    poly.iter().rev().fold(0, |acc, &c| mul(acc, x) ^ c)
}

/// Generator polynomial with roots α^0 … α^(parity-1), highest power first.
fn generator(parity: usize) -> Vec<u8> {
    let mut g = vec![1u8];
    for i in 0..parity {
        let root = exp(i);
        let mut next = vec![0u8; g.len() + 1];
        for (j, &c) in g.iter().enumerate() {
            next[j] ^= c;
            next[j + 1] ^= mul(c, root);
        }
        g = next;
    }
    g
}

/// Returns `data` followed by `parity` check bytes.
pub fn encode(data: &[u8], parity: usize) -> Vec<u8> {
    assert!(parity > 0, "a codeword needs at least one check byte");
    let g = generator(parity);
    let mut remainder = vec![0u8; parity];
    for &byte in data {
        let feedback = byte ^ remainder[0];
        remainder.remove(0);
        remainder.push(0);
        for (r, &coef) in remainder.iter_mut().zip(&g[1..]) {
            *r ^= mul(coef, feedback);
        }
    }
    let mut codeword = data.to_vec();
    codeword.extend(remainder);
    codeword
}

/// Repairs up to `parity / 2` bad bytes in `codeword` and returns its data.
///
/// Returns an error when the damage is beyond repair. Damage beyond the limit
/// can occasionally decode to a different, valid-looking codeword, so callers
/// must still check the data end to end.
pub fn decode(codeword: &[u8], parity: usize) -> Result<Vec<u8>, String> {
    decode_with_erasures(codeword, parity, &[])
}

/// Repairs `codeword` when the positions of some of its bad bytes are known.
/// A known position (an erasure) costs one check byte and an unknown error
/// costs two, so the codeword repairs `parity` erasures, or fewer erasures
/// plus errors while `2 * errors + erasures <= parity`.
///
/// `erasures` are byte positions in `codeword`; the bytes there are ignored.
pub fn decode_with_erasures(
    codeword: &[u8],
    parity: usize,
    erasures: &[usize],
) -> Result<Vec<u8>, String> {
    let len = codeword.len();
    if parity == 0 || len <= parity || len > 255 {
        return Err(format!(
            "cannot decode {len} bytes with {parity} check bytes"
        ));
    }
    if erasures.len() > parity || erasures.iter().any(|&position| position >= len) {
        return Err("damage is beyond repair".to_string());
    }
    let mut word = codeword.to_vec();
    for &position in erasures {
        word[position] = 0;
    }
    let syndromes: Vec<u8> = (0..parity)
        .map(|i| eval_high_first(&word, exp(i)))
        .collect();
    if syndromes.iter().all(|&s| s == 0) {
        return Ok(word[..len - parity].to_vec());
    }

    // Erasure locator Γ(x), constant term first. Its roots are the inverses of
    // the erased bytes' error locators.
    let mut gamma = vec![1u8];
    for &position in erasures {
        let x = exp(len - 1 - position);
        let mut next = vec![0u8; gamma.len() + 1];
        for (i, &c) in gamma.iter().enumerate() {
            next[i] ^= c;
            next[i + 1] ^= mul(c, x);
        }
        gamma = next;
    }
    // Forney syndromes: S(x)·Γ(x) mod x^parity without its first `erasures`
    // terms. They depend only on the unknown errors, so Berlekamp–Massey can
    // find those alone.
    let forney: Vec<u8> = (erasures.len()..parity)
        .map(|i| {
            (0..=i.min(gamma.len() - 1)).fold(0u8, |acc, j| acc ^ mul(gamma[j], syndromes[i - j]))
        })
        .collect();
    let mut locator = poly_mul(&berlekamp_massey(&forney), &gamma);
    while locator.len() > 1 && locator.last() == Some(&0) {
        locator.pop();
    }
    let degree = locator.len() - 1;
    // Error evaluator Ω(x) = S(x)·Ψ(x) mod x^parity, with S(x) the syndromes
    // and Ψ(x) the full locator, erasures included.
    let mut omega = vec![0u8; parity];
    for (i, &s) in syndromes.iter().enumerate() {
        for (j, &l) in locator.iter().enumerate() {
            if i + j < parity {
                omega[i + j] ^= mul(s, l);
            }
        }
    }
    // Formal derivative of Ψ(x): its odd-power terms, shifted down one power.
    let derivative: Vec<u8> = (0..locator.len() - 1)
        .map(|k| if k % 2 == 0 { locator[k + 1] } else { 0 })
        .collect();

    let mut repaired = 0;
    for (position, byte) in word.iter_mut().enumerate() {
        // The byte at `position` multiplies x^(len-1-position); its error
        // locator is X = α^(len-1-position), and Ψ vanishes at X⁻¹.
        let power = len - 1 - position;
        let x_inv = exp(255 - power);
        if eval_low_first(&locator, x_inv) != 0 {
            continue;
        }
        let den = eval_low_first(&derivative, x_inv);
        if den == 0 {
            return Err("damage is beyond repair".to_string());
        }
        let magnitude = mul(exp(power), mul(eval_low_first(&omega, x_inv), inv(den)));
        *byte ^= magnitude;
        repaired += 1;
    }

    if repaired != degree {
        return Err("damage is beyond repair".to_string());
    }
    if (0..parity).any(|i| eval_high_first(&word, exp(i)) != 0) {
        return Err("damage is beyond repair".to_string());
    }
    Ok(word[..len - parity].to_vec())
}

/// Product of two polynomials, constant terms first.
fn poly_mul(a: &[u8], b: &[u8]) -> Vec<u8> {
    let mut out = vec![0u8; a.len() + b.len() - 1];
    for (i, &x) in a.iter().enumerate() {
        for (j, &y) in b.iter().enumerate() {
            out[i + j] ^= mul(x, y);
        }
    }
    out
}

/// Berlekamp–Massey: the shortest error locator Λ(x), constant term first,
/// that generates the syndrome sequence.
fn berlekamp_massey(syndromes: &[u8]) -> Vec<u8> {
    let mut locator = vec![1u8];
    let mut previous = vec![1u8];
    let mut length = 0usize;
    let mut shift = 1usize;
    let mut previous_discrepancy = 1u8;
    for n in 0..syndromes.len() {
        let mut discrepancy = syndromes[n];
        for i in 1..=length {
            if let Some(&c) = locator.get(i) {
                discrepancy ^= mul(c, syndromes[n - i]);
            }
        }
        if discrepancy == 0 {
            shift += 1;
            continue;
        }
        let correction = shifted_scaled(
            &previous,
            mul(discrepancy, inv(previous_discrepancy)),
            shift,
        );
        if 2 * length <= n {
            let old = locator.clone();
            locator = xor_polys(&locator, &correction);
            length = n + 1 - length;
            previous = old;
            previous_discrepancy = discrepancy;
            shift = 1;
        } else {
            locator = xor_polys(&locator, &correction);
            shift += 1;
        }
    }
    while locator.len() > 1 && locator.last() == Some(&0) {
        locator.pop();
    }
    locator
}

fn xor_polys(a: &[u8], b: &[u8]) -> Vec<u8> {
    let mut out = vec![0u8; a.len().max(b.len())];
    for (i, &v) in a.iter().enumerate() {
        out[i] ^= v;
    }
    for (i, &v) in b.iter().enumerate() {
        out[i] ^= v;
    }
    out
}

/// `poly` scaled by `scale` and multiplied by x^`shift`.
fn shifted_scaled(poly: &[u8], scale: u8, shift: usize) -> Vec<u8> {
    let mut out = vec![0u8; poly.len() + shift];
    for (i, &v) in poly.iter().enumerate() {
        out[i + shift] = mul(v, scale);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn message(len: usize) -> Vec<u8> {
        (0..len).map(|i| (i * 31 + 7) as u8).collect()
    }

    #[test]
    fn clean_codewords_decode_to_their_data() {
        for len in [1usize, 41, 223] {
            let data = message(len);
            let codeword = encode(&data, 32);
            assert_eq!(codeword.len(), len + 32);
            assert_eq!(decode(&codeword, 32).unwrap(), data, "length {len}");
        }
    }

    #[test]
    fn up_to_half_the_check_bytes_are_repaired() {
        let data = message(223);
        let mut damaged = encode(&data, 32);
        for k in 0..16 {
            damaged[k * 15 + 2] ^= 0xA5 ^ k as u8;
        }
        assert_eq!(decode(&damaged, 32).unwrap(), data);
    }

    #[test]
    fn a_damaged_last_check_byte_is_repaired() {
        let data = message(223);
        let mut damaged = encode(&data, 32);
        let last = damaged.len() - 1;
        damaged[last] ^= 0x3C;
        assert_eq!(decode(&damaged, 32).unwrap(), data);
    }

    #[test]
    fn short_codewords_carry_their_own_check_bytes() {
        let data = message(41);
        let mut damaged = encode(&data, 16);
        damaged[0] ^= 1;
        damaged[20] ^= 0xFF;
        damaged[55] ^= 0x80;
        assert_eq!(decode(&damaged, 16).unwrap(), data);
    }

    #[test]
    fn too_much_damage_is_not_repaired_to_the_original() {
        let data = message(223);
        let mut damaged = encode(&data, 32);
        for k in 0..17 {
            damaged[k * 14] ^= 0x5A;
        }
        assert!(decode(&damaged, 32).map_or(true, |repaired| repaired != data));
    }

    #[test]
    fn known_bad_bytes_are_repaired_up_to_the_check_bytes() {
        let data = message(223);
        let mut damaged = encode(&data, 32);
        let erasures: Vec<usize> = (0..32).map(|k| k * 7 + 1).collect();
        for &position in &erasures {
            damaged[position] ^= 0x77;
        }
        assert_eq!(decode_with_erasures(&damaged, 32, &erasures).unwrap(), data);
    }

    #[test]
    fn erasures_and_errors_share_the_check_bytes() {
        let data = message(223);
        let mut damaged = encode(&data, 32);
        let erasures: Vec<usize> = (0..20).map(|k| k * 11).collect();
        for &position in &erasures {
            damaged[position] = 0xEE;
        }
        for k in 0..5 {
            damaged[200 + k * 3] ^= 0x3F;
        }
        assert_eq!(decode_with_erasures(&damaged, 32, &erasures).unwrap(), data);
    }

    #[test]
    fn more_erasures_than_check_bytes_are_refused() {
        let data = message(223);
        let damaged = encode(&data, 32);
        let erasures: Vec<usize> = (0..33).collect();
        assert!(decode_with_erasures(&damaged, 32, &erasures).is_err());
    }
}
