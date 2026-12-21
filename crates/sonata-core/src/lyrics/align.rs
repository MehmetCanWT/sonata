//! Pure-Rust CTC/Viterbi forced aligner for Sonata Verse v1 (`[T, 29]` log-probs at 50 fps).
//!
//! Runs ONLY on plain lyrics without trusted LRC/TTML timestamps.

use crate::automix::sonata_models::{VERSE_BLANK_ID, VERSE_OUTPUT_FPS, VERSE_VOCAB};
use crate::lyrics::{LyricLine, LyricVoice, LyricWord, LyricsState};
use anyhow::{bail, ensure, Result};
use sha2::{Digest as _, Sha256};

/// Returns `true` only when lyrics are plain text (never overwrites trusted LRC/TTML timings).
pub fn should_run_verse_alignment(state: &LyricsState) -> bool {
    matches!(state, LyricsState::Plain(lines) if lines.iter().any(|l| !l.trim().is_empty()))
}

/// Computes a deterministic SHA-256 hex identity for plain lyric lines (trimmed non-empty joined by `\n`).
pub fn hash_plain_lyrics(lines: &[String]) -> String {
    let mut hasher = Sha256::new();
    let mut first = true;
    for line in lines {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if !first {
            hasher.update(b"\n");
        }
        hasher.update(trimmed.as_bytes());
        first = false;
    }
    hasher
        .finalize()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// Folds common Turkish and Latin diacritics into ASCII letters for Sonata Verse alignment.
fn fold_latin_char(ch: char) -> char {
    match ch {
        'ç' | 'Ç' => 'c',
        'ğ' | 'Ğ' => 'g',
        'ı' | 'İ' | 'í' | 'ì' | 'î' | 'ï' | 'Í' | 'Ì' | 'Î' | 'Ï' => 'i',
        'ö' | 'Ö' | 'ó' | 'ò' | 'ô' | 'õ' | 'Ó' | 'Ò' | 'Ô' | 'Õ' => 'o',
        'ş' | 'Ş' => 's',
        'ü' | 'Ü' | 'ú' | 'ù' | 'û' | 'Ú' | 'Ù' | 'Û' => 'u',
        'á' | 'à' | 'â' | 'ä' | 'ã' | 'Á' | 'À' | 'Â' | 'Ä' | 'Ã' => 'a',
        'é' | 'è' | 'ê' | 'ë' | 'É' | 'È' | 'Ê' | 'Ë' => 'e',
        'ñ' | 'Ñ' => 'n',
        '’' | '‘' => '\'',
        other => other.to_ascii_lowercase(),
    }
}

/// Maps a lowercase ASCII / Romanized token into its Sonata Verse token ID (`VERSE_VOCAB`).
pub fn verse_token_id(ch: char) -> Option<usize> {
    let folded = fold_latin_char(ch);
    let needle = folded.to_string();
    VERSE_VOCAB
        .iter()
        .enumerate()
        .skip(1) // blank_id = 0
        .find_map(|(idx, tok)| (*tok == needle).then_some(idx))
}

/// Aligns plain lyric lines against Sonata Verse `log_probs` (`[frames, 29]`, row-major).
///
/// Produces `Vec<LyricLine>` with per-word `LyricWord` start/end timestamps shifted by
/// `offset_secs`. Falls back cleanly with an error when tensors or tokens are unusable.
pub fn align_plain_lyrics_with_verse(
    plain_lines: &[String],
    log_probs: &[f32],
    frames: usize,
    fps: f64,
    offset_secs: f64,
) -> Result<Vec<LyricLine>> {
    let vocab_size = VERSE_VOCAB.len();
    ensure!(frames > 0, "verse alignment requires at least 1 frame");
    ensure!(
        log_probs.len() == frames * vocab_size,
        "verse log_probs shape mismatch: expected {} elements ({frames}x{vocab_size}), got {}",
        frames * vocab_size,
        log_probs.len()
    );
    let effective_fps = if fps.is_finite() && fps > 0.0 {
        fps
    } else {
        VERSE_OUTPUT_FPS
    };

    // Flatten words across lines while tracking each word's line index and token span.
    struct WordSpan {
        line_idx: usize,
        text: String,
        token_start: usize,
        token_end: usize,
    }
    let mut tokens: Vec<usize> = Vec::new();
    let mut word_spans: Vec<WordSpan> = Vec::new();
    for (line_idx, line) in plain_lines.iter().enumerate() {
        for raw_word in line.split_whitespace() {
            let word_tokens: Vec<usize> = raw_word.chars().filter_map(verse_token_id).collect();
            if word_tokens.is_empty() {
                continue;
            }
            let start = tokens.len();
            tokens.extend(word_tokens);
            let end = tokens.len();
            word_spans.push(WordSpan {
                line_idx,
                text: raw_word.to_owned(),
                token_start: start,
                token_end: end,
            });
        }
    }
    if tokens.is_empty() || word_spans.is_empty() {
        bail!("no alignable Romanized tokens in plain lyrics");
    }

    // Build expanded CTC state sequence: [blank, t0, blank, t1, ..., t_{N-1}, blank].
    let num_states = 2 * tokens.len() + 1;
    let state_token = |s: usize| -> usize {
        if s.is_multiple_of(2) {
            VERSE_BLANK_ID
        } else {
            tokens[s / 2]
        }
    };
    let neg_inf = f32::NEG_INFINITY;
    let mut dp_prev = vec![neg_inf; num_states];
    let mut dp_curr = vec![neg_inf; num_states];
    let mut back = vec![0u8; frames * num_states]; // 0 = stay, 1 = -1, 2 = -2

    dp_prev[0] = log_probs[state_token(0)];
    if num_states > 1 {
        dp_prev[1] = log_probs[state_token(1)];
    }

    for t in 1..frames {
        let row = &log_probs[t * vocab_size..(t + 1) * vocab_size];
        let back_row = &mut back[t * num_states..(t + 1) * num_states];
        for s in 0..num_states {
            let mut best = dp_prev[s];
            let mut step = 0u8;
            if s >= 1 && dp_prev[s - 1] > best {
                best = dp_prev[s - 1];
                step = 1;
            }
            if s >= 2
                && !s.is_multiple_of(2)
                && state_token(s) != state_token(s - 2)
                && dp_prev[s - 2] > best
            {
                best = dp_prev[s - 2];
                step = 2;
            }
            dp_curr[s] = best + row[state_token(s)];
            back_row[s] = step;
        }
        std::mem::swap(&mut dp_prev, &mut dp_curr);
    }

    // Pick best ending state (last blank or last token).
    let last_state = if num_states >= 2 && dp_prev[num_states - 2] > dp_prev[num_states - 1] {
        num_states - 2
    } else {
        num_states - 1
    };

    // Backtrack frame range [first_frame, last_frame] for each token index.
    let mut tok_start = vec![frames; tokens.len()];
    let mut tok_end = vec![0usize; tokens.len()];
    let mut s = last_state;
    for t in (0..frames).rev() {
        if !s.is_multiple_of(2) {
            let idx = s / 2;
            tok_start[idx] = tok_start[idx].min(t);
            tok_end[idx] = tok_end[idx].max(t);
        }
        let step = back[t * num_states + s] as usize;
        s = s.saturating_sub(step);
    }

    // Assemble timed LyricLine/LyricWord values per line.
    let mut out_lines: Vec<LyricLine> = Vec::with_capacity(plain_lines.len());
    for (line_idx, text) in plain_lines.iter().enumerate() {
        if text.trim().is_empty() {
            continue;
        }
        let mut words = Vec::new();
        for span in word_spans.iter().filter(|w| w.line_idx == line_idx) {
            let start_frame = tok_start[span.token_start..span.token_end]
                .iter()
                .copied()
                .min()
                .unwrap_or(0)
                .min(frames - 1);
            let end_frame = tok_end[span.token_start..span.token_end]
                .iter()
                .copied()
                .max()
                .unwrap_or(start_frame)
                .max(start_frame);
            let start_secs = (start_frame as f64 / effective_fps + offset_secs).max(0.0);
            let end_secs = ((end_frame + 1) as f64 / effective_fps + offset_secs).max(start_secs);
            words.push(LyricWord {
                start_secs,
                end_secs: Some(end_secs),
                text: span.text.clone(),
            });
        }
        let time_secs = words.first().map_or(0.0, |w| w.start_secs);
        out_lines.push(LyricLine {
            time_secs,
            text: text.clone(),
            words,
            voice: LyricVoice::Lead,
        });
    }

    Ok(out_lines)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn never_overwrites_synced_lyrics() {
        let synced = LyricsState::Synced(vec![LyricLine::new(1.0, "hello")]);
        assert!(!should_run_verse_alignment(&synced));
        assert!(should_run_verse_alignment(&LyricsState::Plain(vec![
            "hello world".to_owned()
        ])));
        assert!(!should_run_verse_alignment(&LyricsState::Plain(vec![])));
    }

    #[test]
    fn viterbi_aligns_synthetic_ctc_logits_in_order() {
        let frames = 20;
        let vocab = VERSE_VOCAB.len();
        let mut log_probs = vec![-10.0_f32; frames * vocab];
        // Strongly emit 'h' (t=2..4), 'i' (t=5..7), 'a' (t=12..14), 'b' (t=15..17), else blank.
        let h_id = verse_token_id('h').unwrap();
        let i_id = verse_token_id('i').unwrap();
        let a_id = verse_token_id('a').unwrap();
        let b_id = verse_token_id('b').unwrap();
        for t in 0..frames {
            let active = match t {
                2..=4 => h_id,
                5..=7 => i_id,
                12..=14 => a_id,
                15..=17 => b_id,
                _ => VERSE_BLANK_ID,
            };
            log_probs[t * vocab + active] = 0.0;
        }
        let lines = align_plain_lyrics_with_verse(
            &["hi".to_owned(), "ab".to_owned()],
            &log_probs,
            frames,
            50.0,
            0.0,
        )
        .unwrap();
        assert_eq!(lines.len(), 2);
        assert!(lines[0].time_secs < lines[1].time_secs);
        assert_eq!(lines[0].words.len(), 1);
        assert_eq!(lines[0].words[0].text, "hi");
        assert!((lines[0].words[0].start_secs - 0.04).abs() < 0.03);
        assert!((lines[1].words[0].start_secs - 0.24).abs() < 0.03);
    }

    #[test]
    fn folds_turkish_and_latin_diacritics_and_hashes_plain_lyrics() {
        assert_eq!(verse_token_id('ş'), verse_token_id('s'));
        assert_eq!(verse_token_id('ğ'), verse_token_id('g'));
        assert_eq!(verse_token_id('ı'), verse_token_id('i'));
        assert_eq!(verse_token_id('İ'), verse_token_id('i'));
        assert_eq!(verse_token_id('ç'), verse_token_id('c'));
        assert_eq!(verse_token_id('ö'), verse_token_id('o'));
        assert_eq!(verse_token_id('ü'), verse_token_id('u'));
        assert_eq!(verse_token_id('é'), verse_token_id('e'));
        assert_eq!(verse_token_id('ñ'), verse_token_id('n'));

        let h1 = hash_plain_lyrics(&["  hello  ".to_owned(), "".to_owned(), "world".to_owned()]);
        let h2 = hash_plain_lyrics(&["hello".to_owned(), "world".to_owned()]);
        let h3 = hash_plain_lyrics(&["hello".to_owned(), "other".to_owned()]);
        assert_eq!(h1, h2);
        assert_ne!(h1, h3);
        assert_eq!(h1.len(), 64);
    }

    #[test]
    fn applies_positive_lyric_offset_after_alignment() {
        let frames = 10;
        let vocab = VERSE_VOCAB.len();
        let mut log_probs = vec![-10.0_f32; frames * vocab];
        let a_id = verse_token_id('a').unwrap();
        for t in 0..frames {
            let active = if t == 5 { a_id } else { VERSE_BLANK_ID };
            log_probs[t * vocab + active] = 0.0;
        }
        let lines = align_plain_lyrics_with_verse(&["a".to_owned()], &log_probs, frames, 50.0, 0.5)
            .unwrap();
        assert!((lines[0].time_secs - 0.6).abs() < 0.03);
    }
}
