//! Optional, application-local LGPL decoder. Only the new containers enter this path.
//! The callback owns neither a URL nor credentials, and reads the same cache as Symphonia.
use crate::decoder::{AudioFormatInfo, PcmSource, SymphoniaDecoder};
use crate::error::{AudioError, AudioResult};
use crate::tags::{ReplayGain, Tags};
use std::ffi::{c_char, c_void, CStr};
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;
use std::sync::OnceLock;
use symphonia::core::io::{MediaSource, MediaSourceStream, SeekBuffered};
use symphonia::core::probe::Hint;

type ReadAt = unsafe extern "C" fn(*mut MediaSourceStream, i64, *mut u8, i32) -> i32;
type Tag = unsafe extern "C" fn(*mut c_void, *const c_char) -> *const c_char;
struct Api {
    tag: Option<Tag>,
    open: unsafe extern "C" fn(ReadAt, *mut MediaSourceStream, i64, i32, *mut i64) -> *mut c_void,
    read: unsafe extern "C" fn(*mut c_void, *mut f32, i32) -> i32,
    seek: unsafe extern "C" fn(*mut c_void, i64) -> i32,
    close: unsafe extern "C" fn(*mut c_void),
}

// Resolve all four exports together and keep the module loaded for the lifetime of the process.
unsafe fn load() -> Option<Api> {
    #[cfg(windows)]
    unsafe fn library() -> Option<impl Fn(*const c_char) -> *mut c_void> {
        use std::os::windows::ffi::OsStrExt;
        #[link(name = "kernel32")]
        extern "system" {
            fn LoadLibraryExW(path: *const u16, file: *mut c_void, flags: u32) -> *mut c_void;
            fn GetProcAddress(module: *mut c_void, name: *const c_char) -> *mut c_void;
        }
        let path = std::env::current_exe().ok()?.with_file_name("tfdecode.dll");
        let wide: Vec<_> = path.as_os_str().encode_wide().chain([0]).collect();
        let dll = LoadLibraryExW(wide.as_ptr(), std::ptr::null_mut(), 0x800); // SYSTEM32 for dependencies
        (!dll.is_null()).then_some(move |name| unsafe { GetProcAddress(dll, name) })
    }
    #[cfg(unix)]
    unsafe fn library() -> Option<impl Fn(*const c_char) -> *mut c_void> {
        extern "C" {
            fn dlopen(path: *const c_char, flags: i32) -> *mut c_void;
            fn dlsym(module: *mut c_void, name: *const c_char) -> *mut c_void;
        }
        // Local fixture tests on the build host only. Never search the working directory.
        let path = std::env::var_os("TF_DECODE_LIBRARY")?;
        if !cfg!(test) || !Path::new(&path).is_absolute() {
            return None;
        }
        let path = std::ffi::CString::new(path.as_encoded_bytes()).ok()?;
        let dll = dlopen(path.as_ptr(), 2);
        (!dll.is_null()).then_some(move |name| unsafe { dlsym(dll, name) })
    }
    let symbol = library()?;
    let open = symbol(c"tf_open".as_ptr());
    let read = symbol(c"tf_read".as_ptr());
    let seek = symbol(c"tf_seek".as_ptr());
    let close = symbol(c"tf_close".as_ptr());
    let tag = symbol(c"tf_tag".as_ptr());
    if open.is_null() || read.is_null() || seek.is_null() || close.is_null() {
        return None;
    }
    // Signatures and the info layout are shared with native-core/decode/decode.h.
    Some(Api {
        tag: (!tag.is_null()).then(|| unsafe { std::mem::transmute::<*mut c_void, Tag>(tag) }),
        open: std::mem::transmute(open),
        read: std::mem::transmute(read),
        seek: std::mem::transmute(seek),
        close: std::mem::transmute(close),
    })
}

fn api() -> Option<&'static Api> {
    static API: OnceLock<Option<Api>> = OnceLock::new();
    API.get_or_init(|| unsafe { load() }).as_ref()
}

pub(crate) fn available() -> bool {
    api().is_some()
}

unsafe extern "C" fn read_at(
    src: *mut MediaSourceStream,
    offset: i64,
    buf: *mut u8,
    len: i32,
) -> i32 {
    let src = &mut *src;
    if offset < 0 || len <= 0 {
        return -1;
    }
    if src.stream_position().ok() != Some(offset as u64)
        && src.seek(SeekFrom::Start(offset as u64)).is_err()
    {
        return -1;
    }
    src.read(std::slice::from_raw_parts_mut(buf, len as usize))
        .map_or(-1, |n| n as i32)
}

fn dts_sync(header: &[u8]) -> bool {
    match header {
        [0x7f, 0xfe, 0x80, 0x01, ..] | [0xfe, 0x7f, 0x01, 0x80, ..] => true,
        // Packed DTS carries the last four sync bits in word three.
        [0x1f, 0xff, 0xe8, 0, 0x07, lo, ..] | [0xff, 0x1f, 0, 0xe8, lo, 0x07, ..] => {
            lo & 0xf0 == 0xf0
        }
        _ => false,
    }
}

fn stereo_pcm16(fmt: &[u8]) -> bool {
    let word = |i: usize| u16::from_le_bytes([fmt[i], fmt[i + 1]]);
    fmt.len() >= 16
        && word(2) == 2
        && word(12) == 4
        && word(14) == 16
        && (word(0) == 1
            || word(0) == 0xfffe
                && fmt.len() >= 40
                && word(16) == 22
                && matches!(word(18), 0 | 16)
                && fmt[24..40] == [1, 0, 0, 0, 0, 0, 16, 0, 128, 0, 0, 170, 0, 56, 155, 113])
}

struct CoreFrame {
    bytes: usize,
    samples: usize,
    rate: u64,
}

fn core_frame(header: &[u8]) -> Option<CoreFrame> {
    let header = header.get(..12)?;
    if !dts_sync(header) {
        return None;
    }
    let little = matches!(header[0], 0xfe | 0xff);
    let width = if matches!(header[0], 0x1f | 0xff) {
        14
    } else {
        16
    };
    let mut fields = 0u64;
    for pair in header.chunks_exact(2) {
        let word = if little {
            u16::from_le_bytes([pair[0], pair[1]])
        } else {
            u16::from_be_bytes([pair[0], pair[1]])
        };
        fields = (fields << width) | (word as u64 & ((1 << width) - 1));
    }
    fields >>= 6 * width - 70;
    let rate = fields & 15;
    let samples = (((fields >> 24) & 127) as usize + 1) * 32;
    let bytes = ((fields >> 10) & 16383) as usize + 1;
    if bytes < 96
        || samples % 256 != 0
        || fields >> 32 & 31 != 31
        || fields >> 4 & 63 >= 10
        || !matches!(rate,1..=3|6..=8|11..=13)
    {
        return None;
    }
    let bytes = if width == 14 {
        (bytes * 8).div_ceil(14) * 2
    } else {
        bytes
    };
    Some(CoreFrame {
        bytes,
        samples,
        rate,
    })
}

// DTS-CD requires a PCM16 carrier and two consistent core headers.
// Only zero alignment bytes may occur between the two frames.
fn dts_wave(mut chunks: &[u8]) -> bool {
    let mut pcm = false;
    while chunks.len() >= 8 {
        let len = u32::from_le_bytes(chunks[4..8].try_into().unwrap()) as usize;
        if &chunks[..4] == b"data" {
            if !pcm {
                return false;
            }
            let prefix = &chunks[8..chunks.len().min(8 + len.min(16384))];
            for start in 0..prefix.len().saturating_sub(11) {
                let Some(first) = core_frame(&prefix[start..]) else {
                    continue;
                };
                let mut next = start + first.bytes;
                while prefix.get(next) == Some(&0) {
                    next += 1;
                }
                if next - start > first.bytes.max(first.samples * 4)
                    || prefix.get(next..next + 4) != prefix.get(start..start + 4)
                {
                    continue;
                }
                if let Some(second) = core_frame(&prefix[next..]) {
                    if first.rate == second.rate && next + second.bytes <= len {
                        return true;
                    }
                }
            }
            return false;
        }
        if len > chunks.len() - 8 {
            break;
        }
        if &chunks[..4] == b"fmt " {
            pcm = stereo_pcm16(&chunks[8..8 + len]);
        }
        chunks = chunks.get(8 + len + len % 2..).unwrap_or_default();
    }
    false
}

fn kind(header: &[u8]) -> Option<&'static str> {
    Some(match header.get(..4)? {
        b"MAC " => "APE",
        b"wvpk" => "WavPack",
        b"FORM" if matches!(header.get(8..12), Some(b"AIFF" | b"AIFC")) => "AIFF",
        b"FRM8" if header.get(12..16)? == b"DSD " => "DFF",
        b"DSD " => "DSF",
        b"TTA1" => "TTA",
        b"tBaK" => "TAK",
        b"MPCK" | [b'M', b'P', b'+', _] => "Musepack",
        b"OggS" if header.windows(8).any(|h| h == b"OpusHead") => "Opus",
        b"\x30\x26\xb2\x75" => "WMA",
        _ if dts_sync(header) => "DTS",
        b"RIFF" if header.get(8..12)? == b"WAVE" && dts_wave(&header[12..]) => "DTS",
        _ => return None,
    })
}

pub(crate) fn file(path: &Path, prime: bool) -> AudioResult<Box<dyn PcmSource>> {
    let mut hint = Hint::new();
    if let Some(ext) = path.extension().and_then(|e| e.to_str()) {
        hint.with_extension(ext);
    }
    open(Box::new(File::open(path)?), hint, prime)
}

pub(crate) fn open(
    src: Box<dyn MediaSource>,
    hint: Hint,
    prime: bool,
) -> AudioResult<Box<dyn PcmSource>> {
    let mut stream = MediaSourceStream::new(src, Default::default());
    let mut header = [0u8; 40];
    let extended = if stream.read_exact(&mut header).is_err() {
        None
    } else if &header[..4] == b"RIFF" && &header[8..12] == b"WAVE" {
        let mut prefix = header.to_vec();
        (&mut stream)
            .take(32768 - header.len() as u64)
            .read_to_end(&mut prefix)?;
        kind(&prefix)
    } else {
        kind(&header)
    };
    stream.seek_buffered(0);
    if let Some(name) = extended {
        return Ok(Box::new(LocalDecoder::new(stream, name)?));
    }
    let mut original = SymphoniaDecoder::from_mss(stream, hint)?;
    if prime {
        original.prime()?;
    }
    Ok(Box::new(original))
}

struct LocalDecoder {
    api: &'static Api,
    handle: *mut c_void,
    stream: Box<MediaSourceStream>,
    info: AudioFormatInfo,
    gain: ReplayGain,
    frames: u64,
    position: u64,
}

// The handle only calls back synchronously into the pinned Box, exclusively through &mut self.
unsafe impl Send for LocalDecoder {}

fn failure(code: i64) -> AudioError {
    if code == -2 {
        return std::io::Error::other("原件读取中断").into();
    }
    AudioError::OriginalDecode
}

impl LocalDecoder {
    fn new(stream: MediaSourceStream, name: &str) -> AudioResult<Self> {
        let api = api().ok_or(AudioError::OriginalDecode)?;
        let mut stream = Box::new(stream);
        let size = stream.byte_len().map_or(-1, |n| n as i64);
        let mut meta = [0i64; 4];
        // An older module has no tf_tag and takes a boolean PCM16 parameter.
        // Only a local file or a verified Range source can afford the APEv2 footer.
        let flags = if api.tag.is_some() && stream.is_seekable() && size > 0 {
            2
        } else {
            0
        };
        let handle = unsafe { (api.open)(read_at, &mut *stream, size, flags, meta.as_mut_ptr()) };
        if handle.is_null() {
            return Err(failure(meta[0]));
        }
        let gain = Tags::from_fields(|key| {
            let value = unsafe { (api.tag?)(handle, key.as_ptr()) };
            if value.is_null() {
                return None;
            }
            // Copy before any further operation on the decoder invalidates the dictionary.
            let text = unsafe { CStr::from_ptr(value) }.to_str().ok()?;
            (text.len() <= 128).then(|| text.to_owned())
        });
        let [rate, channels, frames, bits] = meta;
        let info = AudioFormatInfo {
            sample_rate: rate as u32,
            channels: channels as u16,
            bit_depth: if matches!(name, "DSF" | "DFF") {
                1
            } else {
                bits as u16
            },
            duration_ms: (frames * 1000 / rate) as u64,
            codec_name: name.into(),
        };
        Ok(Self {
            api,
            handle,
            stream,
            info,
            gain,
            frames: frames as u64,
            position: 0,
        })
    }
}

impl Drop for LocalDecoder {
    fn drop(&mut self) {
        unsafe { (self.api.close)(self.handle) };
    }
}

impl PcmSource for LocalDecoder {
    fn replay_gain(&self) -> ReplayGain {
        self.gain
    }
    fn format_info(&self) -> &AudioFormatInfo {
        &self.info
    }
    fn is_seekable(&self) -> bool {
        self.stream.is_seekable()
    }
    fn remaining_frames(&self) -> Option<u64> {
        (self.frames != 0).then(|| self.frames.saturating_sub(self.position))
    }
    fn read_frames(&mut self, out: &mut Vec<f32>, max: usize) -> AudioResult<usize> {
        let channels = self.info.channels as usize;
        out.resize(max * channels, 0.0);
        let n = unsafe { (self.api.read)(self.handle, out.as_mut_ptr(), max as i32) };
        if n < 0 {
            out.clear();
            return Err(failure(n.into()));
        }
        out.truncate(n as usize * channels);
        self.position += n as u64;
        Ok(n as usize)
    }
    fn position_ms(&self) -> u64 {
        self.position * 1000 / self.info.sample_rate as u64
    }
    fn seek_ms(&mut self, ms: u64) -> AudioResult<u64> {
        let target = ms.saturating_mul(self.info.sample_rate.into()) / 1000;
        let rc = unsafe { (self.api.seek)(self.handle, target as i64) };
        if rc < 0 {
            return Err(failure(rc.into()));
        }
        self.position = target;
        Ok(self.position_ms())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn keep_existing_containers_on_symphonia() {
        for header in [b"fLaC", b"RIFF", b"ID3 ", b"ftyp", b"OggS"] {
            assert_eq!(kind(header), None);
        }
        assert_eq!(kind(b"MAC "), Some("APE"));
        assert_eq!(kind(b"OggS........OpusHead"), Some("Opus"));
    }

    #[test]
    fn wave_tags_cannot_select_dts() {
        let mut wave = b"RIFF....WAVEJUNK\x04\0\0\0\xff\x1f\0\xe8data\x10\0\0\0".to_vec();
        wave.extend_from_slice(&[0; 16]);
        assert_eq!(kind(&wave), None);
        wave[32..36].copy_from_slice(b"\xff\x1f\0\xe8");
        // A single sync word without a valid carrier or a second frame is PCM.
        assert_eq!(kind(&wave), None);
    }

    #[test]
    fn shared_dts_wave_cases() {
        let hex = |value: &str| {
            value
                .as_bytes()
                .chunks_exact(2)
                .map(|pair| u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap())
                .collect::<Vec<_>>()
        };
        for line in include_str!("../../../testdata/dts-wave.tsv")
            .lines()
            .skip(1)
        {
            let v: Vec<_> = line.split_whitespace().collect();
            let fmt = hex(v[1]);
            let mut wave = b"RIFF....WAVEfmt ".to_vec();
            wave.extend((fmt.len() as u32).to_le_bytes());
            wave.extend(fmt);
            wave.extend(b"data");
            wave.extend(8192u32.to_le_bytes());
            let mut data = vec![0; 8192];
            for (at, header) in [(0, hex(v[2])), (v[3].parse::<usize>().unwrap(), hex(v[4]))] {
                data[at..at + header.len()].copy_from_slice(&header);
            }
            wave.extend(data);
            assert_eq!(kind(&wave) == Some("DTS"), v[5] == "1", "{}", v[0]);
        }
    }

    #[test]
    fn packed_dts_matches_raw_pcm_even_after_seek() {
        let Some(dir) =
            std::env::var_os("TF_DTS_SAMPLES").or_else(|| std::env::var_os("TF_DECODE_SAMPLES"))
        else {
            return;
        };
        let decode = |name| {
            let mut d = file(&Path::new(&dir).join(name), true).unwrap();
            assert_eq!(d.format_info().codec_name, "DTS");
            assert_eq!(d.format_info().duration_ms, 176640 * 1000 / 44100);
            let mut pcm = Vec::new();
            let mut block = Vec::new();
            while d.read_frames(&mut block, 4096).unwrap() > 0 {
                pcm.extend_from_slice(&block);
            }
            assert_eq!(pcm.len(), 176640 * 2);
            d.seek_ms(1000).unwrap();
            assert_eq!(d.read_frames(&mut block, 512).unwrap(), 512);
            assert_eq!(&pcm[88200..88200 + 1024], &block);
            pcm
        };
        let expected = decode("core.dts");
        assert_eq!(expected, decode("packed.wav"));
        assert_eq!(expected, decode("padded.wav"));
        let mut pcm = file(&Path::new(&dir).join("pcm-sync.wav"), true).unwrap();
        assert_ne!(pcm.format_info().codec_name, "DTS");
        assert_eq!(pcm.read_frames(&mut Vec::new(), 512).unwrap(), 512);
    }

    #[test]
    fn apev2_gain_survives_preparation_and_buffering() {
        let Some(dir) = std::env::var_os("TF_DECODE_SAMPLES") else {
            return;
        };
        let dir = Path::new(&dir);
        for ext in ["ape", "wv"] {
            let source = file(&dir.join(format!("gain.{ext}")), true).unwrap();
            let gain = source.replay_gain();
            assert_eq!(gain.track, Some(4.5), "{ext}");
            assert_eq!(gain.album, Some(-3.25));
            assert_eq!(gain.track_peak, Some(0.875));
            assert_eq!(gain.album_peak, Some(0.95));
            let mut buffered =
                crate::pcm_buffer::BufferedPcm::start(source, true, Default::default()).unwrap();
            assert_eq!(buffered.replay_gain().album, gain.album);
            let mut frames = 0;
            let mut data = Vec::new();
            for _ in 0..3000 {
                match buffered.read_frames(&mut data, 1024) {
                    Ok(0) => break,
                    Ok(n) => frames += n,
                    Err(AudioError::Buffering) => {
                        std::thread::sleep(std::time::Duration::from_millis(1))
                    }
                    Err(e) => panic!("{ext}: {e}"),
                }
            }
            assert_eq!(frames, 176400);
            let plain = file(&dir.join(format!("tone.{ext}")), false).unwrap();
            assert!(plain.replay_gain().track.is_none());
        }
    }

    #[test]
    fn generated_files_play_seek_and_prime() {
        let Some(dir) = std::env::var_os("TF_DECODE_SAMPLES") else {
            return;
        };
        assert!(available());
        for ext in [
            "ape", "wv", "aiff", "opus", "dsf", "dff", "tta", "tak", "mpc", "wma", "dts",
        ] {
            let mut d = file(&Path::new(&dir).join(format!("tone.{ext}")), true).unwrap();
            assert!(d.format_info().duration_ms > 3700, "{ext}");
            let mut data = Vec::new();
            assert_eq!(d.read_frames(&mut data, 1024).unwrap(), 1024);
            assert_eq!(d.seek_ms(2000).unwrap(), 2000);
            assert_eq!(d.read_frames(&mut data, 1024).unwrap(), 1024);
            assert!(data.iter().all(|x| x.is_finite()));
        }
    }
}
