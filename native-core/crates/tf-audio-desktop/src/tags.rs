//! 只用文件声明的增益与有效区间，不扫描响度或猜测静音。
use std::io::{Read, Seek, SeekFrom};
use symphonia::core::io::{MediaSource, MediaSourceStream, SeekBuffered};
use symphonia::core::meta::{MetadataRevision, StandardTagKey as Key};
use tf_dsp::{ReplayGainLimiter, ReplayGainMode};

#[derive(Debug, Default, Copy, Clone)]
pub struct ReplayGain {
    pub track: Option<f32>,
    pub album: Option<f32>,
    pub track_peak: Option<f32>,
    pub album_peak: Option<f32>,
}

impl ReplayGain {
    pub fn limiter(self, mode: ReplayGainMode) -> ReplayGainLimiter {
        let mut limiter = ReplayGainLimiter::default();
        limiter.mode = mode;
        let album = self.album.is_some() && (mode == ReplayGainMode::Album || self.track.is_none());
        let peak = if album {
            self.album_peak.or(self.track_peak)
        } else {
            self.track_peak
        };
        if self.track.or(self.album).is_some() {
            limiter.configure_for_track(self.track, self.album, peak);
        }
        limiter
    }
}

#[derive(Default)]
pub(crate) struct Tags {
    pub gain: ReplayGain,
    smpb: Option<(u64, u64, u64)>,
}

impl Tags {
    /// Demuxers that expose a flat tag dictionary use the same parsing and
    /// bounds checks as Symphonia. No additional file reads or loudness analysis.
    pub(crate) fn from_fields(
        mut get: impl FnMut(&std::ffi::CStr) -> Option<String>,
    ) -> ReplayGain {
        use symphonia::core::meta::{MetadataBuilder, Tag, Value};
        let mut metadata = MetadataBuilder::new();
        for key in [
            c"REPLAYGAIN_TRACK_GAIN",
            c"REPLAYGAIN_ALBUM_GAIN",
            c"REPLAYGAIN_TRACK_PEAK",
            c"REPLAYGAIN_ALBUM_PEAK",
        ] {
            if let Some(value) = get(key) {
                metadata.add_tag(Tag::new(None, key.to_str().unwrap(), Value::String(value)));
            }
        }
        let mut tags = Self::default();
        tags.read(Some(&metadata.metadata()));
        tags.gain
    }

    pub fn read(&mut self, meta: Option<&MetadataRevision>) {
        for tag in meta.into_iter().flat_map(|m| m.tags()) {
            let key = tag
                .key
                .rsplit(':')
                .next()
                .unwrap_or_default()
                .to_ascii_uppercase();
            let (field, peak) = match (tag.std_key, key.as_str()) {
                (Some(Key::ReplayGainTrackGain), _) | (_, "REPLAYGAIN_TRACK_GAIN") => {
                    (&mut self.gain.track, false)
                }
                (Some(Key::ReplayGainAlbumGain), _) | (_, "REPLAYGAIN_ALBUM_GAIN") => {
                    (&mut self.gain.album, false)
                }
                (Some(Key::ReplayGainTrackPeak), _) | (_, "REPLAYGAIN_TRACK_PEAK") => {
                    (&mut self.gain.track_peak, true)
                }
                (Some(Key::ReplayGainAlbumPeak), _) | (_, "REPLAYGAIN_ALBUM_PEAK") => {
                    (&mut self.gain.album_peak, true)
                }
                (_, "ITUNSMPB") => {
                    let text = tag.value.to_string();
                    let mut words = text.split_ascii_whitespace().skip(1);
                    let mut hex = || u64::from_str_radix(words.next()?, 16).ok();
                    if let (Some(head), Some(tail), Some(length)) = (hex(), hex(), hex()) {
                        self.smpb = Some((head, tail, length));
                    }
                    continue;
                }
                _ => continue,
            };
            let value = tag.value.to_string().trim().to_ascii_lowercase();
            let number = if peak {
                &value
            } else {
                value.strip_suffix("db").unwrap_or(&value).trim()
            };
            if let Ok(v) = number.parse::<f32>() {
                if v.is_finite() && (if peak { v > 0.0 } else { v.abs() <= 100.0 }) {
                    *field = Some(v);
                }
            }
        }
    }

    pub fn aac_interval(
        &self,
        moov: &[u8],
        track: usize,
        rate: u32,
        total: u64,
    ) -> Option<(u64, u64)> {
        if let Some((head, tail, length)) = self.smpb {
            if let Some(end) = total.checked_sub(tail) {
                if end > head && (length == 0 || end - head == length) {
                    return Some((head, end));
                }
            }
        }
        // Symphonia 0.5 不把 elst 应用到解码包。只接受同一音轨、单段、原速的剪辑。
        let movie = atom(moov, b"mvhd", 0)?;
        let scale = u64::from(be32(movie, if movie[0] == 1 { 20 } else { 12 })?);
        let trak = atom(moov, b"trak", track)?;
        let edit = atom(atom(trak, b"edts", 0)?, b"elst", 0)?;
        if scale == 0 || be32(edit, 4)? != 1 {
            return None;
        }
        let (ticks, head, speed) = match edit[0] {
            0 => (
                u64::from(be32(edit, 8)?),
                u64::from(be32(edit, 12)?),
                be32(edit, 16)?,
            ),
            1 => (be64(edit, 8)?, be64(edit, 16)?, be32(edit, 24)?),
            _ => return None,
        };
        if head >= total || ticks == 0 || speed != 65536 {
            return None;
        }
        // mdhd、包时间戳和头部延迟用音轨时基；剪辑长度却用电影时基，可能只精确到毫秒。
        let rate = u64::from(rate);
        let count = ticks.checked_mul(rate)?.checked_add(scale / 2)? / scale;
        let end = head.checked_add(count)?;
        let end = if end.abs_diff(total) < rate.div_ceil(scale) {
            total
        } else {
            end
        };
        (end > head && end <= total).then_some((head, end))
    }
}

fn be32(b: &[u8], i: usize) -> Option<u32> {
    Some(u32::from_be_bytes(b.get(i..i + 4)?.try_into().ok()?))
}
fn be64(b: &[u8], i: usize) -> Option<u64> {
    Some(u64::from_be_bytes(b.get(i..i + 8)?.try_into().ok()?))
}

fn atom<'a>(mut b: &'a [u8], name: &[u8; 4], mut index: usize) -> Option<&'a [u8]> {
    while b.len() >= 8 {
        let n = be32(b, 0)? as usize;
        if n < 8 || n > b.len() {
            break;
        }
        if &b[4..8] == name {
            if index == 0 {
                return b.get(8..n);
            }
            index -= 1;
        }
        b = &b[n..];
    }
    None
}

// 只对 MP4 走容器索引。不复制 mdat，Range 源重复读到的区间直接来自落地文件。
pub(crate) fn movie_header(stream: &mut MediaSourceStream) -> Vec<u8> {
    let mut header = [0u8; 8];
    let mp4 = stream.read_exact(&mut header).is_ok() && &header[4..] == b"ftyp";
    stream.seek_buffered(0);
    if !mp4 {
        return Vec::new();
    }
    let seek = stream.is_seekable();
    let limit = if seek { 8 << 20 } else { 32 << 10 };
    let mut read = || -> Option<Vec<u8>> {
        let mut pos = 0u64;
        for _ in 0..64 {
            stream.read_exact(&mut header).ok()?;
            let mut size = u64::from(be32(&header, 0)?);
            let mut prefix = 8;
            let movie = &header[4..] == b"moov";
            if size == 1 {
                stream.read_exact(&mut header).ok()?;
                size = u64::from_be_bytes(header);
                prefix = 16;
            }
            let len = size.checked_sub(prefix)?;
            pos = pos.checked_add(size)?;
            if !seek && pos > limit {
                return None;
            }
            if movie {
                if len > limit {
                    return None;
                }
                let mut data = vec![0; len as usize];
                stream.read_exact(&mut data).ok()?;
                return Some(data);
            }
            if seek {
                stream.seek(SeekFrom::Start(pos)).ok()?;
            } else {
                std::io::copy(&mut stream.by_ref().take(len), &mut std::io::sink()).ok()?;
            }
        }
        None
    };
    let data = read().unwrap_or_default();
    if seek {
        let _ = stream.rewind();
    } else {
        stream.seek_buffered(0);
    }
    data
}
