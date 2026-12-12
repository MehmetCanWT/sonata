//! ISO-BMFF sample handling for CENC audio using AES-128-CTR.

use anyhow::{bail, Result};

// Standard FIPS 197 AES S-Box
const SBOX: [u8; 256] = [
    0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab, 0x76,
    0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4, 0x72, 0xc0,
    0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71, 0xd8, 0x31, 0x15,
    0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2, 0xeb, 0x27, 0xb2, 0x75,
    0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6, 0xb3, 0x29, 0xe3, 0x2f, 0x84,
    0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb, 0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf,
    0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45, 0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8,
    0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5, 0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2,
    0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44, 0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
    0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a, 0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb,
    0xe0, 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79,
    0xe7, 0xc8, 0x37, 0x6d, 0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08,
    0xba, 0x78, 0x25, 0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a,
    0x70, 0x3e, 0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e,
    0xe1, 0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
    0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb, 0x16,
];

const RCON: [u8; 10] = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36];

struct Aes128 {
    round_keys: [[u8; 16]; 11],
}

impl Aes128 {
    fn new(key: &[u8; 16]) -> Self {
        let mut rk = [[0u8; 16]; 11];
        rk[0] = *key;
        for r in 1..=10 {
            let prev = rk[r - 1];
            let mut w = [
                SBOX[prev[13] as usize] ^ RCON[r - 1],
                SBOX[prev[14] as usize],
                SBOX[prev[15] as usize],
                SBOX[prev[12] as usize],
            ];
            for i in 0..4 {
                rk[r][i] = prev[i] ^ w[i];
            }
            for col in 1..4 {
                for i in 0..4 {
                    let idx = col * 4 + i;
                    rk[r][idx] = prev[idx] ^ rk[r][idx - 4];
                }
            }
            let _ = &mut w;
        }
        Self { round_keys: rk }
    }

    fn encrypt_block(&self, block: &[u8; 16]) -> [u8; 16] {
        let mut s = *block;
        add_round_key(&mut s, &self.round_keys[0]);
        for round_key in &self.round_keys[1..10] {
            sub_bytes(&mut s);
            shift_rows(&mut s);
            mix_columns(&mut s);
            add_round_key(&mut s, round_key);
        }
        sub_bytes(&mut s);
        shift_rows(&mut s);
        add_round_key(&mut s, &self.round_keys[10]);
        s
    }
}

#[inline]
fn add_round_key(s: &mut [u8; 16], rk: &[u8; 16]) {
    for i in 0..16 {
        s[i] ^= rk[i];
    }
}

#[inline]
fn sub_bytes(s: &mut [u8; 16]) {
    for b in s.iter_mut() {
        *b = SBOX[*b as usize];
    }
}

#[inline]
fn shift_rows(s: &mut [u8; 16]) {
    let t = *s;
    s[1] = t[5];
    s[5] = t[9];
    s[9] = t[13];
    s[13] = t[1];

    s[2] = t[10];
    s[6] = t[14];
    s[10] = t[2];
    s[14] = t[6];

    s[3] = t[15];
    s[7] = t[3];
    s[11] = t[7];
    s[15] = t[11];
}

#[inline]
fn xtime(x: u8) -> u8 {
    (x << 1) ^ (((x >> 7) & 1) * 0x1b)
}

#[inline]
fn mix_columns(s: &mut [u8; 16]) {
    for col in 0..4 {
        let i = col * 4;
        let (a0, a1, a2, a3) = (s[i], s[i + 1], s[i + 2], s[i + 3]);
        let tmp = a0 ^ a1 ^ a2 ^ a3;
        s[i] ^= tmp ^ xtime(a0 ^ a1);
        s[i + 1] ^= tmp ^ xtime(a1 ^ a2);
        s[i + 2] ^= tmp ^ xtime(a2 ^ a3);
        s[i + 3] ^= tmp ^ xtime(a3 ^ a0);
    }
}

/// Applies AES-128-CTR XOR in-place using a 16-byte initial counter block (CENC increments
/// the lower 64-bit big-endian counter in bytes 8..16 per ISO/IEC 23001-7).
fn aes128_ctr_xor_with_offset(
    aes: &Aes128,
    iv16: &[u8; 16],
    byte_offset_in_sample: usize,
    data: &mut [u8],
) {
    let mut counter_block = *iv16;
    let initial_ctr = u64::from_be_bytes([
        counter_block[8],
        counter_block[9],
        counter_block[10],
        counter_block[11],
        counter_block[12],
        counter_block[13],
        counter_block[14],
        counter_block[15],
    ]);
    let mut block_idx = (byte_offset_in_sample / 16) as u64;
    let mut in_block = byte_offset_in_sample % 16;

    let mut pos = 0usize;
    while pos < data.len() {
        let ctr = initial_ctr.wrapping_add(block_idx);
        counter_block[8..16].copy_from_slice(&ctr.to_be_bytes());
        let ks = aes.encrypt_block(&counter_block);
        let take = (16 - in_block).min(data.len() - pos);
        for i in 0..take {
            data[pos + i] ^= ks[in_block + i];
        }
        pos += take;
        block_idx += 1;
        in_block = 0;
    }
}

/// Parses a 32-character hex string into a 16-byte AES-128 key.
pub fn parse_hex_key_16(hex: &str) -> Result<[u8; 16]> {
    let s = hex.trim();
    if s.len() != 32 {
        bail!("decryption key must be 32 hex chars (got {})", s.len());
    }
    let mut out = [0u8; 16];
    for i in 0..16 {
        out[i] = u8::from_str_radix(&s[i * 2..i * 2 + 2], 16)
            .map_err(|_| anyhow::anyhow!("invalid hex in decryption key"))?;
    }
    Ok(out)
}

#[derive(Debug, Clone, Copy)]
struct BoxHeader {
    start: usize,
    payload_start: usize,
    end: usize,
    box_type: [u8; 4],
}

fn read_u16_be(buf: &[u8], off: usize) -> Option<u16> {
    let b = buf.get(off..off + 2)?;
    Some(u16::from_be_bytes([b[0], b[1]]))
}

fn read_u32_be(buf: &[u8], off: usize) -> Option<u32> {
    let b = buf.get(off..off + 4)?;
    Some(u32::from_be_bytes([b[0], b[1], b[2], b[3]]))
}

fn read_i32_be(buf: &[u8], off: usize) -> Option<i32> {
    let b = buf.get(off..off + 4)?;
    Some(i32::from_be_bytes([b[0], b[1], b[2], b[3]]))
}

fn read_u64_be(buf: &[u8], off: usize) -> Option<u64> {
    let b = buf.get(off..off + 8)?;
    Some(u64::from_be_bytes([
        b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7],
    ]))
}

fn iter_boxes(buf: &[u8], start: usize, end: usize) -> Vec<BoxHeader> {
    let mut out = Vec::new();
    let mut pos = start;
    while pos + 8 <= end {
        let size32 = match read_u32_be(buf, pos) {
            Some(v) => v as usize,
            None => break,
        };
        let box_type: [u8; 4] = [buf[pos + 4], buf[pos + 5], buf[pos + 6], buf[pos + 7]];
        let (hdr_len, box_end) = if size32 == 0 {
            (8, end)
        } else if size32 == 1 {
            let Some(size64) = read_u64_be(buf, pos + 8) else {
                break;
            };
            let sz = usize::try_from(size64).unwrap_or(0);
            if sz < 16 || sz > end - pos {
                break;
            }
            (16, pos + sz)
        } else {
            if size32 < 8 || pos + size32 > end {
                break;
            }
            (8, pos + size32)
        };
        out.push(BoxHeader {
            start: pos,
            payload_start: pos + hdr_len,
            end: box_end,
            box_type,
        });
        pos = box_end;
    }
    out
}

struct SampleIvInfo {
    iv: [u8; 16],
    subsamples: Vec<(usize, usize)>, // (clear_bytes, encrypted_bytes)
}

const PIFF_SENC_UUID: [u8; 16] = [
    0xa2, 0x39, 0x4f, 0x52, 0x5a, 0x9b, 0x4f, 0x14, 0xa2, 0x44, 0x6c, 0x42, 0x7c, 0x64, 0x8d, 0xf4,
];

fn is_piff_senc_box(buf: &[u8], hdr: BoxHeader) -> bool {
    &hdr.box_type == b"uuid"
        && hdr.payload_start + 16 <= hdr.end
        && buf[hdr.payload_start..hdr.payload_start + 16] == PIFF_SENC_UUID
}

fn parse_senc(
    buf: &[u8],
    hdr: BoxHeader,
    default_iv_size: usize,
    default_constant_iv: Option<[u8; 16]>,
) -> Option<Vec<SampleIvInfo>> {
    let base = if is_piff_senc_box(buf, hdr) {
        hdr.payload_start + 16
    } else {
        hdr.payload_start
    };
    // FullBox: version(1) + flags(3) + sample_count(4)
    if base + 8 > hdr.end {
        return None;
    }
    let flags =
        ((buf[base + 1] as u32) << 16) | ((buf[base + 2] as u32) << 8) | (buf[base + 3] as u32);
    let use_subsamples = (flags & 0x000002) != 0;
    let sample_count = read_u32_be(buf, base + 4)? as usize;

    let iv_size = match default_iv_size {
        0 => 0,
        16 => 16,
        _ => 8,
    };
    let mut pos = base + 8;
    let mut samples = Vec::with_capacity(sample_count.min(100_000));
    for _ in 0..sample_count {
        if pos + iv_size > hdr.end {
            return None;
        }
        let mut iv = default_constant_iv.unwrap_or([0u8; 16]);
        if iv_size > 0 {
            iv = [0u8; 16];
            iv[..iv_size].copy_from_slice(&buf[pos..pos + iv_size]);
            pos += iv_size;
        }
        let mut subsamples = Vec::new();
        if use_subsamples {
            let sub_count = read_u16_be(buf, pos)? as usize;
            pos += 2;
            for _ in 0..sub_count {
                let clear = read_u16_be(buf, pos)? as usize;
                let enc = read_u32_be(buf, pos + 2)? as usize;
                pos += 6;
                subsamples.push((clear, enc));
            }
        }
        samples.push(SampleIvInfo { iv, subsamples });
    }
    Some(samples)
}

fn decrypt_sample_bytes(aes: &Aes128, sample: &mut [u8], info: &SampleIvInfo) {
    if info.subsamples.is_empty() {
        aes128_ctr_xor_with_offset(aes, &info.iv, 0, sample);
    } else {
        let mut pos = 0usize;
        let mut enc_off = 0usize;
        for &(clear, enc) in &info.subsamples {
            pos = pos.saturating_add(clear);
            if pos >= sample.len() {
                break;
            }
            let end = pos.saturating_add(enc).min(sample.len());
            if end > pos {
                aes128_ctr_xor_with_offset(aes, &info.iv, enc_off, &mut sample[pos..end]);
                enc_off += end - pos;
            }
            pos = end;
        }
    }
}

/// Decrypts an ISO-BMFF CENC (`cenc` AES-128-CTR) MP4/M4A buffer in-place.
///
/// Supports both fragmented MP4 (`moof`/`mdat` with `trun` + `senc`) and non-fragmented MP4
/// (`moov`/`mdat` with `stsz`/`stco`/`co64`/`senc`). Rewrites `enca` -> original `frma` codec
/// and marks `sinf`/`senc` boxes as `free` so standard players (ExoPlayer, mpv, VLC, Symphonia)
/// play the resulting container natively.
pub fn decrypt_cenc_mp4(buf: &mut [u8], key: &[u8; 16]) -> Result<usize> {
    let aes = Aes128::new(key);
    let len = buf.len();
    let top_boxes = iter_boxes(buf, 0, len);

    let mut default_iv_size: usize = 8;
    let mut default_constant_iv: Option<[u8; 16]> = None;
    let mut default_sample_size: usize = 0;
    let mut patches: Vec<(usize, [u8; 4])> = Vec::new();
    let mut decrypted_samples = 0usize;

    // Non-fragmented metadata collected from stbl if present
    let mut stbl_senc: Option<BoxHeader> = None;
    let mut stsz_sizes: Vec<usize> = Vec::new();
    let mut stsc_entries: Vec<(u32, u32)> = Vec::new(); // (first_chunk, samples_per_chunk)
    let mut chunk_offsets: Vec<usize> = Vec::new();

    // Pass 1: inspect moov -> trak -> mdia -> minf -> stbl & mvex -> trex
    for b in &top_boxes {
        if &b.box_type == b"moov" {
            for moov_child in iter_boxes(buf, b.payload_start, b.end) {
                if &moov_child.box_type == b"mvex" {
                    for mvex_child in iter_boxes(buf, moov_child.payload_start, moov_child.end) {
                        if &mvex_child.box_type == b"trex"
                            && mvex_child.payload_start + 24 <= mvex_child.end
                        {
                            if let Some(sz) = read_u32_be(buf, mvex_child.payload_start + 16) {
                                if sz > 0 {
                                    default_sample_size = sz as usize;
                                }
                            }
                        }
                    }
                } else if &moov_child.box_type == b"trak" {
                    for trak_child in iter_boxes(buf, moov_child.payload_start, moov_child.end) {
                        if &trak_child.box_type != b"mdia" {
                            continue;
                        }
                        for mdia_child in iter_boxes(buf, trak_child.payload_start, trak_child.end)
                        {
                            if &mdia_child.box_type != b"minf" {
                                continue;
                            }
                            for minf_child in
                                iter_boxes(buf, mdia_child.payload_start, mdia_child.end)
                            {
                                if &minf_child.box_type != b"stbl" {
                                    continue;
                                }
                                for stbl_child in
                                    iter_boxes(buf, minf_child.payload_start, minf_child.end)
                                {
                                    match &stbl_child.box_type {
                                        b"stsd" => {
                                            // FullBox(4) + entry_count(4)
                                            let entries_start = stbl_child.payload_start + 8;
                                            if entries_start < stbl_child.end {
                                                for entry in
                                                    iter_boxes(buf, entries_start, stbl_child.end)
                                                {
                                                    if &entry.box_type == b"enca" {
                                                        // AudioSampleEntry header is 28 bytes after box header
                                                        let child_start = entry.payload_start + 28;
                                                        if child_start < entry.end {
                                                            let mut orig_fmt: Option<[u8; 4]> =
                                                                None;
                                                            for sub in iter_boxes(
                                                                buf,
                                                                child_start,
                                                                entry.end,
                                                            ) {
                                                                if &sub.box_type == b"sinf" {
                                                                    patches.push((
                                                                        sub.start + 4,
                                                                        *b"free",
                                                                    ));
                                                                    for sc in iter_boxes(
                                                                        buf,
                                                                        sub.payload_start,
                                                                        sub.end,
                                                                    ) {
                                                                        if &sc.box_type == b"frma"
                                                                            && sc.payload_start + 4
                                                                                <= sc.end
                                                                        {
                                                                            orig_fmt = Some([
                                                                                buf[sc
                                                                                    .payload_start],
                                                                                buf[sc
                                                                                    .payload_start
                                                                                    + 1],
                                                                                buf[sc
                                                                                    .payload_start
                                                                                    + 2],
                                                                                buf[sc
                                                                                    .payload_start
                                                                                    + 3],
                                                                            ]);
                                                                        } else if &sc.box_type
                                                                            == b"schi"
                                                                        {
                                                                            for schi_c in iter_boxes(
                                                                                buf,
                                                                                sc.payload_start,
                                                                                sc.end,
                                                                            ) {
                                                                                if &schi_c.box_type == b"tenc" && schi_c.payload_start + 8 <= schi_c.end {
                                                                                    // version(1)+flags(3)+reserved(1)+crypt/skip(1)+isProtected(1)+perSampleIVSize(1)+KID(16)+[constIVSize(1)+constIV]
                                                                                    let is_protected = buf[schi_c.payload_start + 6];
                                                                                    let ivs = buf[schi_c.payload_start + 7] as usize;
                                                                                    if ivs == 8 || ivs == 16 {
                                                                                        default_iv_size = ivs;
                                                                                    } else if ivs == 0 && is_protected != 0 && schi_c.payload_start + 25 <= schi_c.end {
                                                                                        let c_len = buf[schi_c.payload_start + 24] as usize;
                                                                                        if (c_len == 8 || c_len == 16) && schi_c.payload_start + 25 + c_len <= schi_c.end {
                                                                                            let mut civ = [0u8; 16];
                                                                                            civ[..c_len].copy_from_slice(&buf[schi_c.payload_start + 25..schi_c.payload_start + 25 + c_len]);
                                                                                            default_iv_size = 0;
                                                                                            default_constant_iv = Some(civ);
                                                                                        }
                                                                                    }
                                                                                }
                                                                            }
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                            if let Some(fmt) = orig_fmt {
                                                                patches
                                                                    .push((entry.start + 4, fmt));
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        b"senc" => {
                                            stbl_senc = Some(stbl_child);
                                            patches.push((stbl_child.start + 4, *b"free"));
                                        }
                                        b"uuid" if is_piff_senc_box(buf, stbl_child) => {
                                            stbl_senc = Some(stbl_child);
                                            patches.push((stbl_child.start + 4, *b"free"));
                                        }
                                        b"stsz" => {
                                            if stbl_child.payload_start + 12 <= stbl_child.end {
                                                let uniform =
                                                    read_u32_be(buf, stbl_child.payload_start + 4)
                                                        .unwrap_or(0)
                                                        as usize;
                                                let count =
                                                    read_u32_be(buf, stbl_child.payload_start + 8)
                                                        .unwrap_or(0)
                                                        as usize;
                                                if uniform > 0 {
                                                    stsz_sizes = vec![uniform; count.min(500_000)];
                                                } else {
                                                    let mut p = stbl_child.payload_start + 12;
                                                    for _ in 0..count {
                                                        if let Some(sz) = read_u32_be(buf, p) {
                                                            stsz_sizes.push(sz as usize);
                                                            p += 4;
                                                        } else {
                                                            break;
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        b"stsc" => {
                                            if stbl_child.payload_start + 8 <= stbl_child.end {
                                                let count =
                                                    read_u32_be(buf, stbl_child.payload_start + 4)
                                                        .unwrap_or(0)
                                                        as usize;
                                                let mut p = stbl_child.payload_start + 8;
                                                for _ in 0..count {
                                                    if p + 12 > stbl_child.end {
                                                        break;
                                                    }
                                                    let first = read_u32_be(buf, p).unwrap_or(1);
                                                    let spc = read_u32_be(buf, p + 4).unwrap_or(0);
                                                    stsc_entries.push((first, spc));
                                                    p += 12;
                                                }
                                            }
                                        }
                                        b"stco" => {
                                            if stbl_child.payload_start + 8 <= stbl_child.end {
                                                let count =
                                                    read_u32_be(buf, stbl_child.payload_start + 4)
                                                        .unwrap_or(0)
                                                        as usize;
                                                let mut p = stbl_child.payload_start + 8;
                                                for _ in 0..count {
                                                    if let Some(off) = read_u32_be(buf, p) {
                                                        chunk_offsets.push(off as usize);
                                                        p += 4;
                                                    } else {
                                                        break;
                                                    }
                                                }
                                            }
                                        }
                                        b"co64"
                                            if stbl_child.payload_start + 8 <= stbl_child.end =>
                                        {
                                            let count =
                                                read_u32_be(buf, stbl_child.payload_start + 4)
                                                    .unwrap_or(0)
                                                    as usize;
                                            let mut p = stbl_child.payload_start + 8;
                                            for _ in 0..count {
                                                if let Some(off) = read_u64_be(buf, p) {
                                                    chunk_offsets.push(off as usize);
                                                    p += 8;
                                                } else {
                                                    break;
                                                }
                                            }
                                        }
                                        _ => {}
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Pass 2A: non-fragmented MP4 decryption if stbl had senc
    if let Some(senc_hdr) = stbl_senc {
        if let Some(samples) = parse_senc(buf, senc_hdr, default_iv_size, default_constant_iv) {
            let mut sample_idx = 0usize;
            for (chunk_i, &chunk_off) in chunk_offsets.iter().enumerate() {
                let chunk_num = (chunk_i + 1) as u32;
                let spc = stsc_entries
                    .iter()
                    .rev()
                    .find(|(first, _)| *first <= chunk_num)
                    .map(|(_, s)| *s as usize)
                    .unwrap_or(0);
                let mut cursor = chunk_off;
                for _ in 0..spc {
                    if sample_idx >= samples.len() || sample_idx >= stsz_sizes.len() {
                        break;
                    }
                    let sz = stsz_sizes[sample_idx];
                    if cursor + sz <= len {
                        decrypt_sample_bytes(
                            &aes,
                            &mut buf[cursor..cursor + sz],
                            &samples[sample_idx],
                        );
                        decrypted_samples += 1;
                    }
                    cursor += sz;
                    sample_idx += 1;
                }
            }
        }
    }

    // Pass 2B: fragmented MP4 decryption (moof + mdat pairs)
    for (top_idx, b) in top_boxes.iter().enumerate() {
        if &b.box_type != b"moof" {
            continue;
        }
        let next_mdat_payload = top_boxes
            .get(top_idx + 1)
            .filter(|nb| &nb.box_type == b"mdat")
            .map(|nb| nb.payload_start);

        for moof_child in iter_boxes(buf, b.payload_start, b.end) {
            if &moof_child.box_type != b"traf" {
                continue;
            }
            let mut base_data_offset: usize = b.start;
            let mut traf_default_sample_size = default_sample_size;
            let mut senc_hdr: Option<BoxHeader> = None;
            let mut truns: Vec<(Option<i32>, Vec<usize>)> = Vec::new();

            for traf_child in iter_boxes(buf, moof_child.payload_start, moof_child.end) {
                match &traf_child.box_type {
                    b"tfhd" => {
                        if traf_child.payload_start + 8 <= traf_child.end {
                            let flags = ((buf[traf_child.payload_start + 1] as u32) << 16)
                                | ((buf[traf_child.payload_start + 2] as u32) << 8)
                                | (buf[traf_child.payload_start + 3] as u32);
                            let mut p = traf_child.payload_start + 8; // skip version/flags + track_id
                            if (flags & 0x000001) != 0 {
                                if let Some(bdo) = read_u64_be(buf, p) {
                                    base_data_offset = bdo as usize;
                                }
                                p += 8;
                            }
                            if (flags & 0x000002) != 0 {
                                p += 4; // sample_description_index
                            }
                            if (flags & 0x000008) != 0 {
                                p += 4; // default_sample_duration
                            }
                            if (flags & 0x000010) != 0 {
                                if let Some(dss) = read_u32_be(buf, p) {
                                    traf_default_sample_size = dss as usize;
                                }
                            }
                        }
                    }
                    b"trun" => {
                        if traf_child.payload_start + 8 <= traf_child.end {
                            let flags = ((buf[traf_child.payload_start + 1] as u32) << 16)
                                | ((buf[traf_child.payload_start + 2] as u32) << 8)
                                | (buf[traf_child.payload_start + 3] as u32);
                            let count = read_u32_be(buf, traf_child.payload_start + 4).unwrap_or(0)
                                as usize;
                            let mut p = traf_child.payload_start + 8;
                            let data_offset = if (flags & 0x000001) != 0 {
                                let d = read_i32_be(buf, p);
                                p += 4;
                                d
                            } else {
                                None
                            };
                            if (flags & 0x000004) != 0 {
                                p += 4; // first_sample_flags
                            }
                            let has_dur = (flags & 0x000100) != 0;
                            let has_size = (flags & 0x000200) != 0;
                            let has_flags = (flags & 0x000400) != 0;
                            let has_cto = (flags & 0x000800) != 0;
                            let mut sizes = Vec::with_capacity(count.min(100_000));
                            for _ in 0..count {
                                if has_dur {
                                    p += 4;
                                }
                                let sz = if has_size {
                                    let s = read_u32_be(buf, p).unwrap_or(0) as usize;
                                    p += 4;
                                    s
                                } else {
                                    traf_default_sample_size
                                };
                                if has_flags {
                                    p += 4;
                                }
                                if has_cto {
                                    p += 4;
                                }
                                sizes.push(sz);
                            }
                            truns.push((data_offset, sizes));
                        }
                    }
                    b"senc" => {
                        senc_hdr = Some(traf_child);
                        patches.push((traf_child.start + 4, *b"free"));
                    }
                    b"uuid" if is_piff_senc_box(buf, traf_child) => {
                        senc_hdr = Some(traf_child);
                        patches.push((traf_child.start + 4, *b"free"));
                    }
                    _ => {}
                }
            }

            if let Some(sh) = senc_hdr {
                if let Some(samples) = parse_senc(buf, sh, default_iv_size, default_constant_iv) {
                    let mut sample_idx = 0usize;
                    let mut running_cursor = next_mdat_payload.unwrap_or(base_data_offset);
                    for (data_offset, sizes) in truns {
                        let mut cursor = match data_offset {
                            Some(off) => (base_data_offset as isize + off as isize).max(0) as usize,
                            None => running_cursor,
                        };
                        for sz in sizes {
                            if sample_idx >= samples.len() {
                                break;
                            }
                            if cursor + sz <= len {
                                decrypt_sample_bytes(
                                    &aes,
                                    &mut buf[cursor..cursor + sz],
                                    &samples[sample_idx],
                                );
                                decrypted_samples += 1;
                            }
                            cursor += sz;
                            sample_idx += 1;
                        }
                        running_cursor = cursor;
                    }
                }
            }
        }
    }

    for (off, tag) in patches {
        if off + 4 <= len {
            buf[off..off + 4].copy_from_slice(&tag);
        }
    }

    Ok(decrypted_samples)
}

/// Extracts a raw FLAC byte stream (`fLaC` + `STREAMINFO` + concatenated `mdat` frames) from
/// a single-FLAC-track ISO-BMFF container (e.g. Amazon Music `.m4a`/`.mp4`).
#[cfg(any(target_os = "android", test))]
fn extract_mp4_flac_raw(buf: &[u8]) -> Result<Option<Vec<u8>>> {
    let top = iter_boxes(buf, 0, buf.len());
    let mut dfla_info: Option<[u8; 34]> = None;
    let mut flac_track_count = 0usize;

    for moov in top.iter().filter(|b| &b.box_type == b"moov") {
        for trak in iter_boxes(buf, moov.payload_start, moov.end)
            .into_iter()
            .filter(|b| &b.box_type == b"trak")
        {
            for mdia in iter_boxes(buf, trak.payload_start, trak.end)
                .into_iter()
                .filter(|b| &b.box_type == b"mdia")
            {
                for minf in iter_boxes(buf, mdia.payload_start, mdia.end)
                    .into_iter()
                    .filter(|b| &b.box_type == b"minf")
                {
                    for stbl in iter_boxes(buf, minf.payload_start, minf.end)
                        .into_iter()
                        .filter(|b| &b.box_type == b"stbl")
                    {
                        for stsd in iter_boxes(buf, stbl.payload_start, stbl.end)
                            .into_iter()
                            .filter(|b| &b.box_type == b"stsd")
                        {
                            let entries_start = stsd.payload_start + 8;
                            if entries_start >= stsd.end {
                                continue;
                            }
                            for entry in iter_boxes(buf, entries_start, stsd.end)
                                .into_iter()
                                .filter(|b| &b.box_type == b"fLaC")
                            {
                                let child_start = entry.payload_start + 28;
                                if child_start >= entry.end {
                                    continue;
                                }
                                for dfla in iter_boxes(buf, child_start, entry.end)
                                    .into_iter()
                                    .filter(|b| &b.box_type == b"dfLa")
                                {
                                    let start = dfla.payload_start + 4;
                                    anyhow::ensure!(
                                        start + 38 <= dfla.end
                                            && buf[start] & 0x7f == 0
                                            && buf[start + 1..start + 4] == [0, 0, 34],
                                        "Invalid FLAC stream info"
                                    );
                                    let mut info = [0u8; 34];
                                    info.copy_from_slice(&buf[start + 4..start + 38]);
                                    dfla_info = Some(info);
                                    flac_track_count += 1;
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if flac_track_count != 1 {
        return Ok(None);
    }
    let Some(info) = dfla_info else {
        return Ok(None);
    };

    let mdat_bytes: usize = top
        .iter()
        .filter(|b| &b.box_type == b"mdat")
        .map(|b| b.end.saturating_sub(b.payload_start))
        .sum();
    anyhow::ensure!(mdat_bytes > 0, "Missing FLAC frames");

    let mut out = Vec::with_capacity(42 + mdat_bytes);
    out.extend_from_slice(b"fLaC\x80\x00\x00\x22");
    out.extend_from_slice(&info);
    for data in top.iter().filter(|b| &b.box_type == b"mdat") {
        if data.end > data.payload_start {
            out.extend_from_slice(&buf[data.payload_start..data.end]);
        }
    }
    Ok(Some(out))
}

/// Adapt a single FLAC audio track to the native seekable Android extractor.
/// Keep frame bytes intact and derive the exact sample count from decoded blocks.
#[cfg(target_os = "android")]
pub(super) fn native_flac(buf: &mut Vec<u8>) -> Result<bool> {
    let Some(mut out) = extract_mp4_flac_raw(buf)? else {
        return Ok(false);
    };
    let mut reader = claxon::FlacReader::new(&out[..])?;
    let meta = reader.streaminfo();
    let mut frames = reader.blocks();
    let mut samples = 0u64;
    let mut audible = false;
    let mut scratch = Vec::new();
    while let Some(block) = frames.read_next_or_eof(scratch)? {
        anyhow::ensure!(block.channels() == meta.channels, "FLAC channel mismatch");
        samples += u64::from(block.duration());
        audible =
            audible || (0..block.channels()).any(|c| block.channel(c).iter().any(|&x| x != 0));
        scratch = block.into_buffer();
    }
    anyhow::ensure!(audible && samples < (1 << 36), "No usable FLAC samples");
    anyhow::ensure!(
        meta.samples.is_none_or(|n| n == samples),
        "Incomplete FLAC track"
    );
    out[21] = (out[21] & 0xf0) | (samples >> 32) as u8;
    out[22..26].copy_from_slice(&(samples as u32).to_be_bytes());
    *buf = out;
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn aes128_fips_197_test_vector() {
        let key = parse_hex_key_16("2b7e151628aed2a6abf7158809cf4f3c").expect("valid key");
        let aes = Aes128::new(&key);
        let pt: [u8; 16] = [
            0x32, 0x43, 0xf6, 0xa8, 0x88, 0x5a, 0x30, 0x8d, 0x31, 0x31, 0x98, 0xa2, 0xe0, 0x37,
            0x07, 0x34,
        ];
        let expected: [u8; 16] = [
            0x39, 0x25, 0x84, 0x1d, 0x02, 0xdc, 0x09, 0xfb, 0xdc, 0x11, 0x85, 0x97, 0x19, 0x6a,
            0x0b, 0x32,
        ];
        assert_eq!(aes.encrypt_block(&pt), expected);
    }

    #[test]
    fn aes128_ctr_roundtrip_multi_block() {
        let key = parse_hex_key_16("000102030405060708090a0b0c0d0e0f").expect("key");
        let aes = Aes128::new(&key);
        let iv: [u8; 16] = [1, 2, 3, 4, 5, 6, 7, 8, 0, 0, 0, 0, 0, 0, 0, 0];
        let original = b"Synthetic FLAC audio frame payload spanning multiple 16-byte AES blocks!";
        let mut buf = original.to_vec();
        aes128_ctr_xor_with_offset(&aes, &iv, 0, &mut buf);
        assert_ne!(&buf[..], &original[..]);
        aes128_ctr_xor_with_offset(&aes, &iv, 0, &mut buf);
        assert_eq!(&buf[..], &original[..]);
    }

    fn mp4_box(tag: &[u8; 4], payload: &[u8]) -> Vec<u8> {
        let size = (8 + payload.len()) as u32;
        let mut out = Vec::with_capacity(size as usize);
        out.extend_from_slice(&size.to_be_bytes());
        out.extend_from_slice(tag);
        out.extend_from_slice(payload);
        out
    }

    #[test]
    fn extract_mp4_flac_raw_handles_early_mdat_and_auxiliary_track() {
        let mut dfla_payload = Vec::new();
        dfla_payload.extend_from_slice(&[0, 0, 0, 0]); // FullBox version+flags
        dfla_payload.extend_from_slice(&[0x80, 0x00, 0x00, 0x22]); // STREAMINFO header (last, len=34)
        let mut streaminfo = [0u8; 34];
        streaminfo[0] = 0x10; // min block size 4096
        streaminfo[2] = 0x10; // max block size 4096
        dfla_payload.extend_from_slice(&streaminfo);
        let dfla = mp4_box(b"dfLa", &dfla_payload);

        let mut flac_entry_payload = vec![0u8; 28];
        flac_entry_payload.extend_from_slice(&dfla);
        let flac_entry = mp4_box(b"fLaC", &flac_entry_payload);

        let mut stsd_payload = Vec::new();
        stsd_payload.extend_from_slice(&[0, 0, 0, 0, 0, 0, 0, 1]);
        stsd_payload.extend_from_slice(&flac_entry);
        let stsd = mp4_box(b"stsd", &stsd_payload);
        let audio_trak = mp4_box(
            b"trak",
            &mp4_box(b"mdia", &mp4_box(b"minf", &mp4_box(b"stbl", &stsd))),
        );
        let meta_trak = mp4_box(b"trak", &mp4_box(b"mdia", &[]));
        let mut moov_payload = Vec::new();
        moov_payload.extend_from_slice(&meta_trak);
        moov_payload.extend_from_slice(&audio_trak);
        let moov = mp4_box(b"moov", &moov_payload);

        // Place mdat BEFORE moov with tiny ftyp so mdat.payload_start < 42 (tests zero-overlap copy).
        let ftyp = mp4_box(b"ftyp", b"M4A \x00\x00\x00\x00");
        let fake_frame = b"\xff\xf8\x69\x18synthetic_flac_frame";
        let mdat = mp4_box(b"mdat", fake_frame);

        let mut container = Vec::new();
        container.extend_from_slice(&ftyp);
        container.extend_from_slice(&mdat);
        container.extend_from_slice(&moov);

        let raw = extract_mp4_flac_raw(&container)
            .expect("extract ok")
            .expect("single flac track");
        assert_eq!(&raw[..8], b"fLaC\x80\x00\x00\x22");
        assert_eq!(&raw[8..42], &streaminfo);
        assert_eq!(&raw[42..], fake_frame);
    }
}
