//! Safe atomic local audio metadata and embedded cover editing via `lofty`.

use anyhow::{anyhow, Context, Result};
use lofty::config::{ParseOptions, WriteOptions};
use lofty::file::{AudioFile, FileType, TaggedFileExt};
use lofty::picture::{MimeType, Picture, PictureType};
use lofty::prelude::{Accessor, ItemKey};
use lofty::probe::Probe;
use lofty::tag::items::Timestamp;
use lofty::tag::Tag;
use std::fs::{self, File, FileTimes};
use std::io::Read as _;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

static TAG_TMP_SEQ: AtomicU64 = AtomicU64::new(0);

/// Editable metadata tags for a local audio file.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct LocalTrackTags {
    pub title: String,
    pub artist: String,
    pub album: String,
    pub album_artist: String,
    pub genre: String,
    pub year: Option<u32>,
    pub track_number: Option<u32>,
    pub disc_number: Option<u32>,
    pub comment: String,
    pub has_cover: bool,
}

/// Reads metadata tags and detects whether an embedded picture is present.
pub fn read_local_track_tags(path: &Path) -> Result<LocalTrackTags> {
    let tagged = Probe::open(path)
        .with_context(|| format!("cannot open {}", path.display()))?
        .options(ParseOptions::new().read_cover_art(true))
        .read()
        .with_context(|| format!("cannot read tags from {}", path.display()))?;

    let Some(tag) = tagged.primary_tag().or_else(|| tagged.first_tag()) else {
        return Ok(LocalTrackTags::default());
    };

    let has_cover = !tag.pictures().is_empty();
    let year = tag
        .date()
        .and_then(|d| (d.year > 0).then_some(u32::from(d.year)));

    Ok(LocalTrackTags {
        title: tag.title().map(|v| v.trim().to_owned()).unwrap_or_default(),
        artist: tag
            .artist()
            .map(|v| v.trim().to_owned())
            .unwrap_or_default(),
        album: tag.album().map(|v| v.trim().to_owned()).unwrap_or_default(),
        album_artist: tag
            .get_string(ItemKey::AlbumArtist)
            .map(|v| v.trim().to_owned())
            .unwrap_or_default(),
        genre: tag.genre().map(|v| v.trim().to_owned()).unwrap_or_default(),
        year,
        track_number: tag.track().filter(|n| *n > 0),
        disc_number: tag.disk().filter(|n| *n > 0),
        comment: tag
            .comment()
            .map(|v| v.trim().to_owned())
            .unwrap_or_default(),
        has_cover,
    })
}

/// Atomically writes metadata tags and optionally replaces or removes front cover artwork.
pub fn write_local_track_tags(
    path: &Path,
    tags: &LocalTrackTags,
    cover_bytes: Option<&[u8]>,
    remove_cover: bool,
    keep_timestamps: bool,
) -> Result<()> {
    let before = if keep_timestamps {
        fs::metadata(path).ok()
    } else {
        None
    };

    let apply_edit = |target: &Path| -> Result<()> {
        edit_file_in_place(target, tags, cover_bytes, remove_cover)
    };

    match TempDraft::beside(path) {
        Some(draft) => {
            apply_edit(&draft.path)?;
            if let Err(err) = draft.replace() {
                tracing::debug!(
                    "local_tags: atomic rename failed for {}, falling back in-place: {err}",
                    path.display()
                );
                apply_edit(path)?;
            }
        }
        None => {
            apply_edit(path)?;
        }
    }

    if let Some(meta) = before {
        let mut times = FileTimes::new();
        if let Ok(modified) = meta.modified() {
            times = times.set_modified(modified);
        }
        if let Ok(accessed) = meta.accessed() {
            times = times.set_accessed(accessed);
        }
        let _ = File::options()
            .write(true)
            .open(path)
            .and_then(|f| f.set_times(times));
    }

    Ok(())
}

fn edit_file_in_place(
    path: &Path,
    tags: &LocalTrackTags,
    cover_bytes: Option<&[u8]>,
    remove_cover: bool,
) -> Result<()> {
    let mut tagged = Probe::open(path)
        .with_context(|| format!("cannot open {}", path.display()))?
        .read()
        .with_context(|| format!("cannot read tags from {}", path.display()))?;

    if tagged.primary_tag().is_none() {
        let kind = tagged.primary_tag_type();
        tagged.insert_tag(Tag::new(kind));
    }

    let kinds: Vec<_> = tagged.tags().iter().map(Tag::tag_type).collect();
    if kinds.is_empty() {
        return Err(anyhow!("{} cannot hold metadata tags", path.display()));
    }

    let picture = match cover_bytes {
        Some(bytes) if !bytes.is_empty() => {
            let mime = detect_image_mime(bytes);
            Some(
                Picture::unchecked(bytes.to_vec())
                    .pic_type(PictureType::CoverFront)
                    .mime_type(mime)
                    .build(),
            )
        }
        _ => None,
    };

    for kind in kinds {
        if let Some(tag) = tagged.tag_mut(kind) {
            set_optional_text(tag, ItemKey::TrackTitle, &tags.title);
            set_optional_text(tag, ItemKey::TrackArtist, &tags.artist);
            set_optional_text(tag, ItemKey::AlbumTitle, &tags.album);
            set_optional_text(tag, ItemKey::AlbumArtist, &tags.album_artist);
            set_optional_text(tag, ItemKey::Genre, &tags.genre);
            set_optional_text(tag, ItemKey::Comment, &tags.comment);

            match tags.year.and_then(|y| u16::try_from(y).ok()) {
                Some(year) if year > 0 => tag.set_date(Timestamp {
                    year,
                    ..Timestamp::default()
                }),
                _ => tag.remove_date(),
            }
            match tags.track_number.filter(|n| *n > 0) {
                Some(n) => tag.set_track(n),
                None => tag.remove_track(),
            }
            match tags.disc_number.filter(|n| *n > 0) {
                Some(n) => tag.set_disk(n),
                None => tag.remove_disk(),
            }

            if remove_cover {
                tag.remove_picture_type(PictureType::CoverFront);
                while !tag.pictures().is_empty() {
                    tag.remove_picture(0);
                }
            } else if let Some(ref pic) = picture {
                tag.remove_picture_type(PictureType::CoverFront);
                tag.push_picture(pic.clone());
            }
        }
    }

    let stacked = matches!(tagged.file_type(), FileType::Mpeg | FileType::Aac);
    let options = WriteOptions::default().use_id3v23(stacked && leads_with_id3v23(path));
    tagged
        .save_to_path(path, options)
        .with_context(|| format!("cannot save tags to {}", path.display()))?;
    if stacked {
        drop_stacked_id3v2(path)?;
    }
    Ok(())
}

fn set_optional_text(tag: &mut Tag, key: ItemKey, raw: &str) {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        tag.remove_key(key);
    } else {
        tag.insert_text(key, trimmed.to_owned());
    }
}

fn detect_image_mime(bytes: &[u8]) -> MimeType {
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        MimeType::Png
    } else if bytes.starts_with(b"RIFF") && bytes.get(8..12) == Some(b"WEBP") {
        MimeType::from_str("image/webp")
    } else {
        MimeType::Jpeg
    }
}

fn leads_with_id3v23(path: &Path) -> bool {
    let mut header = [0u8; 4];
    File::open(path)
        .and_then(|mut f| f.read_exact(&mut header))
        .is_ok_and(|()| header == *b"ID3\x03")
}

fn id3v2_len(bytes: &[u8]) -> Option<usize> {
    let header = bytes.get(..10)?;
    if &header[..3] != b"ID3" || header[6..].iter().any(|b| *b >= 0x80) {
        return None;
    }
    let size = header[6..]
        .iter()
        .fold(0usize, |acc, b| (acc << 7) | usize::from(*b));
    let footer = if header[5] & 0x10 != 0 { 10 } else { 0 };
    Some(10 + size + footer).filter(|len| *len <= bytes.len())
}

fn drop_stacked_id3v2(path: &Path) -> Result<()> {
    let bytes = fs::read(path).with_context(|| format!("cannot read {}", path.display()))?;
    let Some(first) = id3v2_len(&bytes) else {
        return Ok(());
    };
    let mut end = first;
    while let Some(len) = bytes.get(end..).and_then(id3v2_len) {
        end += len;
    }
    if end == first {
        return Ok(());
    }
    let mut kept = Vec::with_capacity(bytes.len() - (end - first));
    kept.extend_from_slice(&bytes[..first]);
    kept.extend_from_slice(&bytes[end..]);
    fs::write(path, kept).with_context(|| format!("cannot compact ID3v2 in {}", path.display()))
}

struct TempDraft {
    path: PathBuf,
    target: PathBuf,
}

impl TempDraft {
    fn beside(path: &Path) -> Option<Self> {
        let target = fs::canonicalize(path).ok()?;
        let name = target.file_name()?.to_string_lossy();
        let seq = TAG_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let draft =
            target.with_file_name(format!(".sonata-tag-{}-{seq}-{name}", std::process::id()));
        let mut copy = File::options()
            .write(true)
            .create_new(true)
            .open(&draft)
            .ok()?;
        let draft = Self {
            path: draft,
            target,
        };
        let copied = File::open(&draft.target).and_then(|mut original| {
            std::io::copy(&mut original, &mut copy)?;
            copy.set_permissions(original.metadata()?.permissions())
        });
        if copied.is_err() {
            return None;
        }
        Some(draft)
    }

    fn replace(self) -> std::io::Result<()> {
        fs::rename(&self.path, &self.target)
    }
}

impl Drop for TempDraft {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.path);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn synthetic_flac() -> Vec<u8> {
        let mut flac = Vec::new();
        flac.extend_from_slice(b"fLaC");
        flac.push(0x00);
        flac.extend_from_slice(&[0x00, 0x00, 34]);
        flac.extend_from_slice(&[0u8; 34]);
        let mut vc = Vec::new();
        vc.extend_from_slice(&6u32.to_le_bytes());
        vc.extend_from_slice(b"Sonata");
        vc.extend_from_slice(&1u32.to_le_bytes());
        let tag = b"TITLE=Initial Title";
        vc.extend_from_slice(&(tag.len() as u32).to_le_bytes());
        vc.extend_from_slice(tag);
        let vc_len = vc.len() as u32;
        flac.push(0x84);
        flac.push(((vc_len >> 16) & 0xFF) as u8);
        flac.push(((vc_len >> 8) & 0xFF) as u8);
        flac.push((vc_len & 0xFF) as u8);
        flac.extend_from_slice(&vc);
        flac
    }

    fn synthetic_png() -> Vec<u8> {
        // Minimal 1x1 PNG header bytes accepted by lofty picture storage.
        vec![
            0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D, b'I', b'H',
            b'D', b'R', 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x02, 0x00, 0x00,
            0x00, 0x90, 0x77, 0x53, 0xDE,
        ]
    }

    #[test]
    fn roundtrips_flac_tags_and_cover_atomically() {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_nanos());
        let dir = std::env::temp_dir().join(format!(
            "sonata_local_tags_{}_{}",
            std::process::id(),
            nanos
        ));
        fs::create_dir_all(&dir).expect("create temp dir");
        let path = dir.join("test-track.flac");
        fs::write(&path, synthetic_flac()).expect("write synthetic flac");

        let updated = LocalTrackTags {
            title: "Edited Title".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            album_artist: "Test Album Artist".to_string(),
            genre: "Electronic".to_string(),
            year: Some(2025),
            track_number: Some(3),
            disc_number: Some(1),
            comment: "Unit test comment".to_string(),
            has_cover: false,
        };
        let png = synthetic_png();
        write_local_track_tags(&path, &updated, Some(&png), false, true)
            .expect("write tags with cover");

        let read_back = read_local_track_tags(&path).expect("read back tags");
        assert_eq!(read_back.title, "Edited Title");
        assert_eq!(read_back.artist, "Test Artist");
        assert_eq!(read_back.album, "Test Album");
        assert_eq!(read_back.album_artist, "Test Album Artist");
        assert_eq!(read_back.genre, "Electronic");
        assert_eq!(read_back.year, Some(2025));
        assert_eq!(read_back.track_number, Some(3));
        assert_eq!(read_back.disc_number, Some(1));
        assert_eq!(read_back.comment, "Unit test comment");
        assert!(read_back.has_cover);

        write_local_track_tags(&path, &read_back, None, true, true).expect("remove cover");
        let after_remove = read_local_track_tags(&path).expect("read back after remove");
        assert!(!after_remove.has_cover);

        let _ = fs::remove_dir_all(&dir);
    }
}
