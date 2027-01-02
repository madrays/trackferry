//! 桌面端异步音频播放引擎控制面。
//!
//! 职责：
//! - 独立音频工作线程执行 解码 -> 10 段参量 EQ -> ReplayGain 软限幅 -> 淡入淡出/Gapless -> 输出后端 -> 出声对齐 32 段 FFT 频谱
//! - 控制指令通过无阻塞通道发送（Play/Pause/Seek/PreloadNext/SetVolume/SetEq/SetExclusive）
//! - 高频播放时钟与 32 段频谱通过原子快照暴露，供 WinUI 3 / macOS UI 按 60/120fps 直接拉取

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicU8, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use serde::{Deserialize, Serialize};

#[cfg(test)]
use crate::decoder::SymphoniaDecoder;
use crate::decoder::{PcmSource, SynthAudioSource};
use crate::dsp::{
    DspSettings, EqPreset, FadeProcessor, ReplayGainLimiter, ReplayGainMode, SmoothEq,
    SpectrumAnalyzer32, SpectrumSnapshot, EQ_BAND_COUNT,
};
use crate::error::{AudioError, AudioResult};
use crate::output::coreaudio::CoreAudioBackend;
use crate::output::null_backend::NullAudioBackend;
use crate::output::wasapi::WasapiBackend;
use crate::output::{AudioBackend, AudioDeviceInfo, OutputShareMode, OutputStreamConfig};
use crate::tags::ReplayGain;
use crate::transition::{NextSlot, Overlap};

// Shared with TfAudioClockSnapshot in the desktop bridge. Seeking changes the
// bookmark only. A successful device write confirms the current source.
pub(crate) const ORIGINAL_FAILED: u8 = 1;
pub(crate) const READ_FAILED: u8 = 2;
pub(crate) const AWAITING_OUTPUT: u8 = 4;

/// 引擎状态快照（粗粒度 JSON 导出）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct EngineSnapshot {
    pub backend: String,
    pub is_playing: bool,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub sample_rate: u32,
    pub bit_depth: u16,
    pub share_mode: OutputShareMode,
    pub volume: f32,
    pub eq_preset: EqPreset,
    pub eq_gains_db: [f32; EQ_BAND_COUNT],
    pub stereo_width: f32,
    pub output_latency_ms: u64,
    pub gapless_preloaded: bool,
    pub last_error: Option<String>,
}

/// 内部播放控制指令。
enum DecoderInput {
    File(PathBuf),
    Prepared(Box<dyn PcmSource>),
}

impl DecoderInput {
    fn open(self) -> AudioResult<Box<dyn PcmSource>> {
        match self {
            Self::File(path) => crate::extended::file(&path, false),
            Self::Prepared(decoder) => Ok(decoder),
        }
    }
}

enum EngineCommand {
    PlaySource {
        source: DecoderInput,
        start_paused: bool,
        track_gain_db: Option<f32>,
        album_gain_db: Option<f32>,
        peak: Option<f32>,
        reply: Option<mpsc::SyncSender<AudioResult<()>>>,
    },
    PlaySynth {
        style: String,
        sample_rate: u32,
        duration_ms: u64,
        reply: Option<mpsc::SyncSender<AudioResult<()>>>,
    },
    PreloadNextSource {
        source: DecoderInput,
    },
    PreloadNextSynth {
        style: String,
        sample_rate: u32,
        duration_ms: u64,
    },
    Pause {
        reply: Option<mpsc::SyncSender<AudioResult<()>>>,
    },
    Resume {
        reply: Option<mpsc::SyncSender<AudioResult<()>>>,
    },
    Stop,
    Seek(u64),
    SetVolume(f32),
    SetEqPreset(EqPreset),
    SetEqGains([f32; EQ_BAND_COUNT]),
    SetDsp(DspSettings),
    SetCrossfadeMs(u32),
    SetOutputDevice {
        device_id: Option<String>,
        exclusive: bool,
        reply: Option<mpsc::SyncSender<AudioResult<()>>>,
    },
    SetReplayGainMode(ReplayGainMode),
    SetExclusive(bool),
    Shutdown,
}

/// 无锁共享原子时钟与状态区。
struct SharedAtomics {
    is_playing: AtomicBool,
    position_ms: AtomicU64,
    duration_ms: AtomicU64,
    sample_rate: AtomicU32,
    bit_depth: AtomicU32,
    output_latency_ms: AtomicU64,
    volume_bits: AtomicU32,
    exclusive: AtomicBool,
    next: Mutex<NextSlot>,
    seek_generation: AtomicU64,
    seekable: AtomicBool,
    frame_sequence: AtomicU64,
    crossfade_ms: AtomicU32,
    spectrum: Arc<SpectrumSnapshot>,
    eq_preset: Mutex<EqPreset>,
    eq_gains: Mutex<[f32; EQ_BAND_COUNT]>,
    stereo_width_bits: AtomicU32,
    played_codec: AtomicU32,
    source_flags: AtomicU8,
    last_error: Mutex<Option<String>>,
    backend_name: &'static str,
}

/// 桌面端异步音频引擎句柄。
pub struct DesktopAudioEngine {
    tx: mpsc::Sender<EngineCommand>,
    shared: Arc<SharedAtomics>,
    worker: Option<JoinHandle<()>>,
}

impl DesktopAudioEngine {
    /// 启动桌面端播放引擎。
    /// - `force_null_backend == true` 时强制使用无声卡测试后端（适用于 CI / 命令行验证）；
    /// - 否则在 Windows 自动选择 WASAPI、macOS 自动选择 CoreAudio、其余平台选择 Null 后端。
    pub fn start(force_null_backend: bool) -> Self {
        let backend: Box<dyn AudioBackend> = if force_null_backend {
            Box::new(NullAudioBackend::new(12))
        } else {
            #[cfg(target_os = "windows")]
            {
                Box::new(WasapiBackend::new())
            }
            #[cfg(target_os = "macos")]
            {
                Box::new(CoreAudioBackend::new())
            }
            #[cfg(not(any(target_os = "windows", target_os = "macos")))]
            {
                Box::new(NullAudioBackend::new(12))
            }
        };

        Self::with_backend(backend)
    }
    fn with_backend(backend: Box<dyn AudioBackend>) -> Self {
        let backend_name = backend.backend_name();
        let spectrum = Arc::new(SpectrumSnapshot::new());
        let shared = Arc::new(SharedAtomics {
            is_playing: AtomicBool::new(false),
            position_ms: AtomicU64::new(0),
            duration_ms: AtomicU64::new(0),
            sample_rate: AtomicU32::new(48_000),
            bit_depth: AtomicU32::new(24),
            output_latency_ms: AtomicU64::new(backend.output_latency_ms()),
            volume_bits: AtomicU32::new(0.85f32.to_bits()),
            exclusive: AtomicBool::new(false),
            next: Mutex::default(),
            seek_generation: AtomicU64::new(0),
            seekable: AtomicBool::new(true),
            frame_sequence: AtomicU64::new(0),
            crossfade_ms: AtomicU32::new(0),
            spectrum: spectrum.clone(),
            eq_preset: Mutex::new(EqPreset::Flat),
            eq_gains: Mutex::new([0.0; EQ_BAND_COUNT]),
            stereo_width_bits: AtomicU32::new(1.0f32.to_bits()),
            played_codec: AtomicU32::new(0),
            source_flags: AtomicU8::new(AWAITING_OUTPUT),
            last_error: Mutex::new(None),
            backend_name,
        });

        let (tx, rx) = mpsc::channel::<EngineCommand>();
        let worker_shared = shared.clone();
        let worker = thread::Builder::new()
            .name("tf-audio-engine".to_string())
            .spawn(move || run_audio_worker(backend, rx, worker_shared, spectrum))
            .expect("启动音频工作线程失败");

        Self {
            tx,
            shared,
            worker: Some(worker),
        }
    }

    /// 枚举当前平台可用输出设备。
    pub fn list_devices(&self) -> AudioResult<Vec<AudioDeviceInfo>> {
        if self.shared.backend_name == "null" {
            NullAudioBackend::default().list_devices()
        } else if self.shared.backend_name == "wasapi" {
            WasapiBackend::new().list_devices()
        } else {
            CoreAudioBackend::new().list_devices()
        }
    }

    /// 播放本地音频文件（FLAC / WAV / MP3 / AAC / ALAC）。
    pub fn play_file(
        &self,
        path: impl Into<PathBuf>,
        track_gain_db: Option<f32>,
        album_gain_db: Option<f32>,
        peak: Option<f32>,
    ) -> AudioResult<()> {
        self.send(EngineCommand::PlaySource {
            source: DecoderInput::File(path.into()),
            start_paused: false,
            track_gain_db,
            album_gain_db,
            peak,
            reply: None,
        })
    }

    /// 同步等待音频工作线程完成解码器探测与输出设备打开，确保 C-ABI 能拿到真实失败码。
    pub fn play_file_sync(
        &self,
        path: impl Into<PathBuf>,
        track_gain_db: Option<f32>,
        album_gain_db: Option<f32>,
        peak: Option<f32>,
    ) -> AudioResult<()> {
        self.play_source_sync(
            DecoderInput::File(path.into()),
            false,
            track_gain_db,
            album_gain_db,
            peak,
        )
    }

    pub(crate) fn load_prepared(
        &self,
        decoder: Box<dyn PcmSource>,
        track_gain_db: Option<f32>,
        preload: bool,
    ) -> AudioResult<()> {
        let source = DecoderInput::Prepared(decoder);
        if preload {
            self.send(EngineCommand::PreloadNextSource { source })
        } else {
            self.play_source_sync(source, false, track_gain_db, None, None)
        }
    }

    pub(crate) fn stage(&self, decoder: Box<dyn PcmSource>, gain: Option<f32>) -> AudioResult<()> {
        self.play_source_sync(DecoderInput::Prepared(decoder), true, gain, None, None)
    }

    fn play_source_sync(
        &self,
        source: DecoderInput,
        start_paused: bool,
        track_gain_db: Option<f32>,
        album_gain_db: Option<f32>,
        peak: Option<f32>,
    ) -> AudioResult<()> {
        let (rtx, rrx) = mpsc::sync_channel(1);
        self.send(EngineCommand::PlaySource {
            source,
            start_paused,
            track_gain_db,
            album_gain_db,
            peak,
            reply: Some(rtx),
        })?;
        rrx.recv_timeout(Duration::from_secs(5))
            .map_err(|_| AudioError::Internal("等待音频文件打开超时".to_string()))?
    }

    /// 播放内置多风格合成测试音源（免登录测试模式零依赖真实出声）。
    pub fn play_synth(
        &self,
        style: impl Into<String>,
        sample_rate: u32,
        duration_ms: u64,
    ) -> AudioResult<()> {
        self.send(EngineCommand::PlaySynth {
            style: style.into(),
            sample_rate,
            duration_ms,
            reply: None,
        })
    }

    /// 同步打开内置合成测试音源（供桌面免登录演示模式真实出声与频谱渲染）。
    pub fn play_synth_sync(
        &self,
        style: impl Into<String>,
        sample_rate: u32,
        duration_ms: u64,
    ) -> AudioResult<()> {
        let (rtx, rrx) = mpsc::sync_channel(1);
        self.send(EngineCommand::PlaySynth {
            style: style.into(),
            sample_rate,
            duration_ms,
            reply: Some(rtx),
        })?;
        rrx.recv_timeout(Duration::from_secs(5))
            .map_err(|_| AudioError::Internal("等待合成音源打开超时".to_string()))?
    }

    /// 预加载下一首本地音频文件（无缝切歌 Gapless）。
    pub fn preload_next_file(&self, path: impl Into<PathBuf>) -> AudioResult<()> {
        self.send(EngineCommand::PreloadNextSource {
            source: DecoderInput::File(path.into()),
        })
    }

    /// 预加载下一首合成音源（用于免登录测试模式验证 Gapless 无缝衔接）。
    pub fn preload_next_synth(
        &self,
        style: impl Into<String>,
        sample_rate: u32,
        duration_ms: u64,
    ) -> AudioResult<()> {
        self.send(EngineCommand::PreloadNextSynth {
            style: style.into(),
            sample_rate,
            duration_ms,
        })
    }

    pub(crate) fn queue_next(&self, token: u64, source: Box<dyn PcmSource>) -> bool {
        let mut slot = self.shared.next.lock().unwrap();
        if token == 0
            || slot.pending.is_some()
            || !self.shared.is_playing.load(Ordering::Acquire)
            || source.format_info().sample_rate != self.shared.sample_rate.load(Ordering::Relaxed)
        {
            return false;
        }
        slot.pending = Some((token, source));
        true
    }

    pub(crate) fn transitioned(&self, token: u64, cancel: bool) -> bool {
        let mut slot = self.shared.next.lock().unwrap();
        if cancel && slot.pending.as_ref().is_some_and(|p| p.0 == token) {
            slot.pending = None;
        }
        token != 0 && token == slot.selected
    }

    pub fn pause(&self) -> AudioResult<()> {
        self.send(EngineCommand::Pause { reply: None })
    }

    pub fn pause_sync(&self) -> AudioResult<()> {
        let (rtx, rrx) = mpsc::sync_channel(1);
        self.send(EngineCommand::Pause { reply: Some(rtx) })?;
        rrx.recv_timeout(Duration::from_secs(2))
            .map_err(|_| AudioError::Internal("等待音频暂停超时".to_string()))?
    }

    pub fn resume(&self) -> AudioResult<()> {
        self.send(EngineCommand::Resume { reply: None })
    }

    pub fn resume_sync(&self) -> AudioResult<()> {
        let (rtx, rrx) = mpsc::sync_channel(1);
        self.send(EngineCommand::Resume { reply: Some(rtx) })?;
        rrx.recv_timeout(Duration::from_secs(2))
            .map_err(|_| AudioError::Internal("等待音频恢复超时".to_string()))?
    }

    pub fn stop(&self) -> AudioResult<()> {
        self.send(EngineCommand::Stop)
    }

    pub fn seek_ms(&self, position_ms: u64) -> AudioResult<()> {
        self.seek_ms_with_generation(position_ms).map(|_| ())
    }

    pub fn seek_ms_with_generation(&self, position_ms: u64) -> AudioResult<u64> {
        if !self.shared.seekable.load(Ordering::Relaxed) {
            return Err(AudioError::UnsupportedFormat("音源暂不支持拖动".to_owned()));
        }
        let gen = self.shared.seek_generation.fetch_add(1, Ordering::Relaxed) + 1;
        self.send(EngineCommand::Seek(position_ms))?;
        Ok(gen)
    }

    pub fn set_volume(&self, volume: f32) -> AudioResult<()> {
        self.send(EngineCommand::SetVolume(volume.clamp(0.0, 1.5)))
    }

    pub fn set_eq_preset(&self, preset: EqPreset) -> AudioResult<()> {
        self.send(EngineCommand::SetEqPreset(preset))
    }

    pub fn set_eq_gains(&self, gains_db: [f32; EQ_BAND_COUNT]) -> AudioResult<()> {
        self.send(EngineCommand::SetEqGains(gains_db))
    }

    /// 一次下发整套音效设置（10 段、前级、防削波、低音、声场、平衡）。
    pub fn set_dsp(&self, settings: DspSettings) -> AudioResult<()> {
        self.send(EngineCommand::SetDsp(settings))
    }

    pub fn set_crossfade_ms(&self, crossfade_ms: u32) -> AudioResult<()> {
        self.shared
            .crossfade_ms
            .store(crossfade_ms.min(12_000), Ordering::Relaxed);
        self.send(EngineCommand::SetCrossfadeMs(crossfade_ms.min(12_000)))
    }

    pub fn set_output_device(&self, device_id: Option<String>, exclusive: bool) -> AudioResult<()> {
        self.send(EngineCommand::SetOutputDevice {
            device_id,
            exclusive,
            reply: None,
        })
    }

    pub fn set_output_device_sync(
        &self,
        device_id: Option<String>,
        exclusive: bool,
    ) -> AudioResult<()> {
        let (rtx, rrx) = mpsc::sync_channel(1);
        self.send(EngineCommand::SetOutputDevice {
            device_id,
            exclusive,
            reply: Some(rtx),
        })?;
        rrx.recv_timeout(Duration::from_secs(5))
            .map_err(|_| AudioError::Internal("等待切换音频输出设备超时".to_string()))?
    }

    pub fn read_seek_generation(&self) -> u64 {
        self.shared.seek_generation.load(Ordering::Relaxed)
    }

    pub fn read_frame_sequence(&self) -> u64 {
        self.shared.frame_sequence.load(Ordering::Relaxed)
    }

    pub fn set_replay_gain_mode(&self, mode: ReplayGainMode) -> AudioResult<()> {
        self.send(EngineCommand::SetReplayGainMode(mode))
    }

    pub fn set_exclusive(&self, exclusive: bool) -> AudioResult<()> {
        self.send(EngineCommand::SetExclusive(exclusive))
    }

    /// 零锁读取 32 段出声对齐 FFT 频谱与峰值保持数组。
    pub fn read_spectrum(&self) -> ([f32; 32], [f32; 32]) {
        self.shared.spectrum.load()
    }

    /// 零锁读取播放时钟 `(position_ms, duration_ms, is_playing)`。
    pub fn read_clock(&self) -> (u64, u64, bool) {
        (
            self.shared.position_ms.load(Ordering::Relaxed),
            self.shared.duration_ms.load(Ordering::Relaxed),
            self.shared.is_playing.load(Ordering::Relaxed),
        )
    }

    /// 导出引擎完整状态快照。
    pub(crate) fn played_codec(&self) -> u8 {
        self.shared.played_codec.load(Ordering::Acquire) as u8
    }

    pub(crate) fn source_flags(&self) -> u8 {
        self.shared.source_flags.load(Ordering::Acquire)
    }

    #[cfg(test)]
    pub(crate) fn original_failed(&self) -> bool {
        self.source_flags() & ORIGINAL_FAILED != 0
    }

    pub fn snapshot(&self) -> EngineSnapshot {
        EngineSnapshot {
            backend: self.shared.backend_name.to_string(),
            is_playing: self.shared.is_playing.load(Ordering::Relaxed),
            position_ms: self.shared.position_ms.load(Ordering::Relaxed),
            duration_ms: self.shared.duration_ms.load(Ordering::Relaxed),
            sample_rate: self.shared.sample_rate.load(Ordering::Relaxed),
            bit_depth: self.shared.bit_depth.load(Ordering::Relaxed) as u16,
            share_mode: if self.shared.exclusive.load(Ordering::Relaxed) {
                OutputShareMode::Exclusive
            } else {
                OutputShareMode::Shared
            },
            volume: f32::from_bits(self.shared.volume_bits.load(Ordering::Relaxed)),
            eq_preset: *self.shared.eq_preset.lock().unwrap(),
            eq_gains_db: *self.shared.eq_gains.lock().unwrap(),
            stereo_width: f32::from_bits(self.shared.stereo_width_bits.load(Ordering::Relaxed)),
            output_latency_ms: self.shared.output_latency_ms.load(Ordering::Relaxed),
            gapless_preloaded: self.shared.next.lock().unwrap().pending.is_some(),
            last_error: self.shared.last_error.lock().unwrap().clone(),
        }
    }

    fn send(&self, cmd: EngineCommand) -> AudioResult<()> {
        self.tx
            .send(cmd)
            .map_err(|_| AudioError::Internal("音频引擎工作线程已退出".to_string()))
    }
}

impl Drop for DesktopAudioEngine {
    fn drop(&mut self) {
        let _ = self.tx.send(EngineCommand::Shutdown);
        if let Some(handle) = self.worker.take() {
            let _ = handle.join();
        }
    }
}

impl SharedAtomics {
    fn submitted(&self) {
        self.source_flags
            .fetch_and(!AWAITING_OUTPUT, Ordering::Release);
        self.frame_sequence.fetch_add(1, Ordering::Relaxed);
    }

    fn record_codec(&self, info: &crate::decoder::AudioFormatInfo) {
        self.played_codec.store(
            match info.codec_name.as_str() {
                "MP3" => 1,
                "AAC" => 2,
                "DTS" => 3,
                _ => 0,
            },
            Ordering::Release,
        );
    }
}

fn run_audio_worker(
    mut backend: Box<dyn AudioBackend>,
    rx: mpsc::Receiver<EngineCommand>,
    shared: Arc<SharedAtomics>,
    spectrum_snap: Arc<SpectrumSnapshot>,
) {
    let mut current_source: Option<Box<dyn PcmSource>> = None;
    let mut overlap: Option<Overlap> = None;
    let mut gain = ReplayGain::default();
    let mut is_playing = false;
    let mut share_mode = OutputShareMode::Shared;
    let mut volume = 0.85f32;
    let mut selected_device_id: Option<String> = None;
    let mut eq = SmoothEq::new(48_000);
    let mut rg = ReplayGainLimiter::default();
    let unity = ReplayGainLimiter::default();
    let mut fade = FadeProcessor::default();
    let mut spectrum = SpectrumAnalyzer32::new(48_000, spectrum_snap);
    let mut pcm_buf = Vec::with_capacity(2048);
    let mut playout_clock_ms: u64 = 0;

    let open_output_for_source = |backend: &mut Box<dyn AudioBackend>,
                                  device_id: Option<&str>,
                                  src: &dyn PcmSource,
                                  mode: OutputShareMode,
                                  eq: &mut SmoothEq,
                                  spectrum: &mut SpectrumAnalyzer32,
                                  shared: &SharedAtomics|
     -> AudioResult<()> {
        let info = src.format_info();
        let negotiated = backend.open(
            device_id,
            OutputStreamConfig {
                sample_rate: info.sample_rate,
                channels: info.channels,
                bit_depth: info.bit_depth.max(16),
                share_mode: mode,
            },
        )?;
        eq.set_sample_rate(negotiated.sample_rate);
        spectrum.set_sample_rate(negotiated.sample_rate);
        shared
            .sample_rate
            .store(negotiated.sample_rate, Ordering::Relaxed);
        shared
            .bit_depth
            .store(negotiated.bit_depth as u32, Ordering::Relaxed);
        shared
            .duration_ms
            .store(info.duration_ms, Ordering::Relaxed);
        shared.record_codec(info);
        shared.seekable.store(src.is_seekable(), Ordering::Relaxed);
        shared
            .output_latency_ms
            .store(backend.output_latency_ms(), Ordering::Relaxed);
        Ok(())
    };

    loop {
        // 消费全部挂起控制命令
        loop {
            let cmd = if is_playing {
                match rx.try_recv() {
                    Ok(c) => Some(c),
                    Err(mpsc::TryRecvError::Empty) => None,
                    Err(mpsc::TryRecvError::Disconnected) => Some(EngineCommand::Shutdown),
                }
            } else {
                match rx.recv_timeout(Duration::from_millis(20)) {
                    Ok(c) => Some(c),
                    Err(mpsc::RecvTimeoutError::Timeout) => None,
                    Err(mpsc::RecvTimeoutError::Disconnected) => Some(EngineCommand::Shutdown),
                }
            };

            let Some(cmd) = cmd else {
                break;
            };

            if matches!(
                &cmd,
                EngineCommand::PlaySource { .. }
                    | EngineCommand::PlaySynth { .. }
                    | EngineCommand::Stop
                    | EngineCommand::Seek(_)
                    | EngineCommand::SetOutputDevice { .. }
                    | EngineCommand::SetExclusive(_)
            ) {
                shared.next.lock().unwrap().pending = None;
                overlap = None;
            }
            match cmd {
                EngineCommand::Shutdown => {
                    let _ = backend.close();
                    shared.is_playing.store(false, Ordering::Relaxed);
                    return;
                }
                EngineCommand::PlaySource {
                    source,
                    start_paused,
                    track_gain_db,
                    album_gain_db,
                    peak,
                    reply,
                } => {
                    shared
                        .source_flags
                        .store(AWAITING_OUTPUT, Ordering::Release);
                    let res = match source.open() {
                        Ok(dec) => {
                            gain = dec.replay_gain();
                            gain.track = gain.track.or(track_gain_db);
                            gain.album = gain.album.or(album_gain_db);
                            gain.track_peak = gain.track_peak.or(peak);
                            rg = gain.limiter(rg.mode);
                            match open_output_for_source(
                                &mut backend,
                                selected_device_id.as_deref(),
                                dec.as_ref(),
                                share_mode,
                                &mut eq,
                                &mut spectrum,
                                &shared,
                            ) {
                                Ok(()) => {
                                    *shared.last_error.lock().unwrap() = None;
                                    fade.start_ramp(0.0, 1.0, 20, dec.format_info().sample_rate);
                                    current_source = Some(dec);
                                    is_playing = !start_paused;
                                    shared.position_ms.store(0, Ordering::Relaxed);
                                    shared.is_playing.store(is_playing, Ordering::Relaxed);
                                    Ok(())
                                }
                                Err(e) => {
                                    *shared.last_error.lock().unwrap() = Some(e.to_string());
                                    is_playing = false;
                                    current_source = None;
                                    shared.is_playing.store(false, Ordering::Relaxed);
                                    Err(e)
                                }
                            }
                        }
                        Err(e) => {
                            *shared.last_error.lock().unwrap() = Some(e.to_string());
                            is_playing = false;
                            current_source = None;
                            shared.is_playing.store(false, Ordering::Relaxed);
                            Err(e)
                        }
                    };
                    if let Some(tx) = reply {
                        let _ = tx.send(res);
                    }
                }
                EngineCommand::PlaySynth {
                    style,
                    sample_rate,
                    duration_ms,
                    reply,
                } => {
                    let src = SynthAudioSource::new(style, sample_rate, duration_ms);
                    gain = ReplayGain {
                        track: Some(-2.0),
                        track_peak: Some(0.95),
                        ..Default::default()
                    };
                    rg = gain.limiter(rg.mode);
                    let res = match open_output_for_source(
                        &mut backend,
                        selected_device_id.as_deref(),
                        &src,
                        share_mode,
                        &mut eq,
                        &mut spectrum,
                        &shared,
                    ) {
                        Ok(()) => {
                            *shared.last_error.lock().unwrap() = None;
                            fade.start_ramp(0.0, 1.0, 20, sample_rate);
                            current_source = Some(Box::new(src));
                            is_playing = true;
                            shared
                                .source_flags
                                .store(AWAITING_OUTPUT, Ordering::Release);
                            shared.position_ms.store(0, Ordering::Relaxed);
                            shared.is_playing.store(true, Ordering::Relaxed);
                            Ok(())
                        }
                        Err(e) => {
                            *shared.last_error.lock().unwrap() = Some(e.to_string());
                            is_playing = false;
                            current_source = None;
                            shared.is_playing.store(false, Ordering::Relaxed);
                            Err(e)
                        }
                    };
                    if let Some(tx) = reply {
                        let _ = tx.send(res);
                    }
                }
                EngineCommand::PreloadNextSource { source } => {
                    if let Ok(dec) = source.open() {
                        shared.next.lock().unwrap().pending = Some((0, dec));
                    }
                }
                EngineCommand::PreloadNextSynth {
                    style,
                    sample_rate,
                    duration_ms,
                } => {
                    shared.next.lock().unwrap().pending = Some((
                        0,
                        Box::new(SynthAudioSource::new(style, sample_rate, duration_ms)),
                    ));
                }
                EngineCommand::Pause { reply } => {
                    is_playing = false;
                    shared.is_playing.store(false, Ordering::Relaxed);
                    let _ = backend.flush();
                    if let Some(tx) = reply {
                        let _ = tx.send(Ok(()));
                    }
                }
                EngineCommand::Resume { reply } => {
                    let res = if current_source.is_some() {
                        if !is_playing {
                            let sr = shared.sample_rate.load(Ordering::Relaxed);
                            fade.start_ramp(0.0, 1.0, 20, sr);
                            is_playing = true;
                            shared.is_playing.store(true, Ordering::Relaxed);
                        }
                        Ok(())
                    } else {
                        Err(AudioError::Internal("尚未加载可播放的音频源".to_string()))
                    };
                    if let Some(tx) = reply {
                        let _ = tx.send(res);
                    }
                }
                EngineCommand::Stop => {
                    shared
                        .source_flags
                        .store(AWAITING_OUTPUT, Ordering::Release);
                    is_playing = false;
                    current_source = None;
                    shared.is_playing.store(false, Ordering::Relaxed);
                    shared.position_ms.store(0, Ordering::Relaxed);
                    shared.seekable.store(true, Ordering::Relaxed);
                    let _ = backend.flush();
                }
                EngineCommand::Seek(target_ms) => {
                    if let Some(src) = current_source.as_mut() {
                        match src.seek_ms(target_ms) {
                            Ok(actual) => {
                                shared.position_ms.store(actual, Ordering::Relaxed);
                                let _ = backend.flush();
                                let sr = src.format_info().sample_rate;
                                fade.start_ramp(0.0, 1.0, 15, sr);
                            }
                            Err(AudioError::OriginalDecode) => {
                                // Local files seek synchronously. Recover at the target, not the
                                // previous output clock, just as for a failed buffered seek.
                                is_playing = false;
                                shared.position_ms.store(target_ms, Ordering::Relaxed);
                                shared
                                    .source_flags
                                    .fetch_or(ORIGINAL_FAILED, Ordering::Release);
                                shared.is_playing.store(false, Ordering::Relaxed);
                                let _ = backend.flush();
                            }
                            Err(_) => {}
                        }
                    }
                }
                EngineCommand::SetVolume(v) => {
                    volume = v;
                    shared.volume_bits.store(v.to_bits(), Ordering::Relaxed);
                }
                EngineCommand::SetEqPreset(preset) => {
                    eq.set_preset(preset);
                    *shared.eq_preset.lock().unwrap() = preset;
                    *shared.eq_gains.lock().unwrap() = eq.gains_db();
                    shared
                        .stereo_width_bits
                        .store(eq.stereo_width().to_bits(), Ordering::Relaxed);
                }
                EngineCommand::SetEqGains(gains) => {
                    eq.set_gains_db(gains);
                    *shared.eq_gains.lock().unwrap() = eq.gains_db();
                }
                EngineCommand::SetDsp(settings) => {
                    eq.set_settings(settings);
                    *shared.eq_gains.lock().unwrap() = eq.gains_db();
                    shared
                        .stereo_width_bits
                        .store(eq.stereo_width().to_bits(), Ordering::Relaxed);
                }
                EngineCommand::SetCrossfadeMs(ms) => {
                    shared.crossfade_ms.store(ms, Ordering::Relaxed);
                }
                EngineCommand::SetOutputDevice {
                    device_id,
                    exclusive,
                    reply,
                } => {
                    let prev_device = selected_device_id.clone();
                    let prev_mode = share_mode;
                    selected_device_id = device_id;
                    share_mode = if exclusive {
                        OutputShareMode::Exclusive
                    } else {
                        OutputShareMode::Shared
                    };
                    shared.exclusive.store(exclusive, Ordering::Relaxed);
                    let res = if let Some(src) = current_source.as_deref() {
                        match open_output_for_source(
                            &mut backend,
                            selected_device_id.as_deref(),
                            src,
                            share_mode,
                            &mut eq,
                            &mut spectrum,
                            &shared,
                        ) {
                            Ok(()) => {
                                *shared.last_error.lock().unwrap() = None;
                                Ok(())
                            }
                            Err(e) => {
                                *shared.last_error.lock().unwrap() = Some(e.to_string());
                                // 切换独占或指定设备失败时，恢复原配置避免播放中断
                                selected_device_id = prev_device;
                                share_mode = prev_mode;
                                shared.exclusive.store(
                                    prev_mode == OutputShareMode::Exclusive,
                                    Ordering::Relaxed,
                                );
                                let _ = open_output_for_source(
                                    &mut backend,
                                    selected_device_id.as_deref(),
                                    src,
                                    share_mode,
                                    &mut eq,
                                    &mut spectrum,
                                    &shared,
                                );
                                Err(e)
                            }
                        }
                    } else {
                        Ok(())
                    };
                    if let Some(tx) = reply {
                        let _ = tx.send(res);
                    }
                }
                EngineCommand::SetReplayGainMode(mode) => {
                    rg = gain.limiter(mode);
                }
                EngineCommand::SetExclusive(excl) => {
                    share_mode = if excl {
                        OutputShareMode::Exclusive
                    } else {
                        OutputShareMode::Shared
                    };
                    shared.exclusive.store(excl, Ordering::Relaxed);
                    if let Some(src) = current_source.as_deref() {
                        let _ = open_output_for_source(
                            &mut backend,
                            selected_device_id.as_deref(),
                            src,
                            share_mode,
                            &mut eq,
                            &mut spectrum,
                            &shared,
                        );
                    }
                }
            }
        }

        if !is_playing {
            continue;
        }

        let Some(src) = current_source.as_mut() else {
            is_playing = false;
            shared.is_playing.store(false, Ordering::Relaxed);
            continue;
        };

        let block = if let Some(old) = &mut overlap {
            old.read(src.as_mut(), &mut pcm_buf, 1024)
        } else {
            let plan = shared
                .next
                .lock()
                .unwrap()
                .frames_before_mix(src.as_ref(), shared.crossfade_ms.load(Ordering::Relaxed));
            let (count, fade_frames) = match plan {
                Some((0, length)) => (length.min(1024) as usize, length),
                Some((before, _)) => (before.min(1024) as usize, 0),
                None => (1024, 0),
            };
            let read = src.read_frames(&mut pcm_buf, count);
            if matches!(read, Ok(n) if n == 0 || fade_frames > 0) {
                // 只有这里交换音源，同时交接编号和时钟。声卡失败后恢复的也是这个音源。
                let mut slot = shared.next.lock().unwrap();
                if slot.ready(src.as_ref()) {
                    let (token, next) = slot.pending.take().unwrap();
                    let previous = std::mem::replace(src, next);
                    slot.selected = token;
                    shared
                        .source_flags
                        .store(AWAITING_OUTPUT, Ordering::Release);
                    shared.position_ms.store(0, Ordering::Relaxed);
                    shared
                        .duration_ms
                        .store(src.format_info().duration_ms, Ordering::Relaxed);
                    shared.record_codec(src.format_info());
                    shared.seekable.store(src.is_seekable(), Ordering::Relaxed);
                    drop(slot);
                    if !pcm_buf.is_empty() && fade_frames > 0 {
                        overlap = Some(Overlap {
                            source: previous,
                            tags: gain,
                            total: fade_frames,
                            done: 0,
                            tail: std::mem::take(&mut pcm_buf),
                        });
                    }
                    gain = src.replay_gain();
                    rg = gain.limiter(rg.mode);
                    continue;
                }
            }
            read
        };

        match block {
            Ok(0) => {
                // 未准备好或格式不匹配，按实际结束位置交给上层正常切歌。
                let pending = backend.unsubmitted_frames() != 0;
                match backend.drain() {
                    Ok(()) => {
                        if pending {
                            shared.submitted();
                        }
                        let position = src.position_ms();
                        shared.position_ms.store(position, Ordering::Relaxed);
                        shared.duration_ms.store(position, Ordering::Relaxed);
                    }
                    Err(error) => *shared.last_error.lock().unwrap() = Some(error.to_string()),
                }
                is_playing = false;
                shared.is_playing.store(false, Ordering::Release);
                shared.next.lock().unwrap().pending = None;
            }
            Ok(frames) => {
                let mixed = overlap.is_some();
                if let Some(old) = &mut overlap {
                    if old.mix(&mut pcm_buf, &rg, rg.mode) {
                        overlap = None;
                    }
                }
                eq.process_stereo_interleaved(&mut pcm_buf);
                (if mixed { &unity } else { &rg }).process_with_volume(&mut pcm_buf, volume);
                fade.process_stereo(&mut pcm_buf);

                let sr = src.format_info().sample_rate.max(8_000);
                let chunk_ms = (frames as u64 * 1000) / sr as u64;
                let latency_ms = backend.output_latency_ms();
                spectrum.push_stereo_pcm(&pcm_buf, playout_clock_ms, latency_ms);
                playout_clock_ms = playout_clock_ms.saturating_add(chunk_ms.max(1));
                spectrum.flush_due_frames(playout_clock_ms);

                // WASAPI 至少打开两个声道。单声道逐帧复制，避免把相邻采样错当左右声道。
                if src.format_info().channels == 1
                    && backend.active_config().is_some_and(|cfg| cfg.channels == 2)
                {
                    pcm_buf.resize(frames * 2, 0.0);
                    for i in (0..frames).rev() {
                        pcm_buf[i * 2] = pcm_buf[i];
                        pcm_buf[i * 2 + 1] = pcm_buf[i];
                    }
                }
                if let Err(e) = backend.write_interleaved_f32(&pcm_buf).and_then(|written| {
                    if written == 0 {
                        Err(AudioError::OutputDevice("输出未接收音频".into()))
                    } else {
                        // A full exclusive packet may straddle two tracks. Only the
                        // samples beyond the software tail have reached the device.
                        if written > backend.unsubmitted_frames() {
                            shared.submitted();
                        }
                        Ok(())
                    }
                }) {
                    *shared.last_error.lock().unwrap() = Some(e.to_string());
                    is_playing = false;
                    shared.is_playing.store(false, Ordering::Relaxed);
                    continue;
                }

                // 写入后才知道还有多少采样留在独占输出的未满整包中。
                let pos = src
                    .position_ms()
                    .saturating_sub(backend.output_latency_ms());
                shared.position_ms.store(pos, Ordering::Relaxed);
                // 无声卡测试后端按轻微节流推进，避免空转吃满单核同时保证测试高速完成
                if shared.backend_name == "null" {
                    thread::sleep(Duration::from_millis(2));
                }
            }
            Err(AudioError::Buffering) => {
                thread::sleep(Duration::from_millis(2));
            }
            Err(e) => {
                // The range reader exhausted its retries. Resume must reopen it at
                // the last clock position, never wait on an already-ended worker.
                let reason = if matches!(e, AudioError::OriginalDecode) {
                    ORIGINAL_FAILED
                } else {
                    READ_FAILED
                };
                shared.source_flags.fetch_or(reason, Ordering::Release);
                current_source = None;
                overlap = None;
                shared.next.lock().unwrap().pending = None;
                *shared.last_error.lock().unwrap() = Some(e.to_string());
                is_playing = false;
                shared.is_playing.store(false, Ordering::Relaxed);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Recorder {
        output: Arc<Mutex<Vec<f32>>>,
        config: Option<OutputStreamConfig>,
        start: Option<mpsc::Receiver<()>>,
        fail_at: Option<usize>,
        packet_frames: Option<usize>,
    }
    impl AudioBackend for Recorder {
        fn backend_name(&self) -> &'static str {
            "recorder"
        }
        fn list_devices(&self) -> AudioResult<Vec<AudioDeviceInfo>> {
            Ok(vec![])
        }
        fn open(
            &mut self,
            _: Option<&str>,
            cfg: OutputStreamConfig,
        ) -> AudioResult<OutputStreamConfig> {
            assert!(self.config.is_none(), "衔接时不应重开输出");
            self.config = Some(cfg);
            Ok(cfg)
        }
        fn active_config(&self) -> Option<OutputStreamConfig> {
            self.config
        }
        fn write_interleaved_f32(&mut self, buf: &[f32]) -> AudioResult<usize> {
            if let Some(rx) = self.start.take() {
                rx.recv_timeout(Duration::from_secs(2)).unwrap();
            }
            let mut output = self.output.lock().unwrap();
            if self.fail_at == Some(output.len() / 2) {
                self.fail_at = None;
                return Err(AudioError::OutputDevice("测试设备写入失败".into()));
            }
            output.extend_from_slice(buf);
            Ok(buf.len() / 2)
        }
        fn unsubmitted_frames(&self) -> usize {
            self.packet_frames
                .map_or(0, |packet| self.output.lock().unwrap().len() / 2 % packet)
        }
        fn output_latency_ms(&self) -> u64 {
            // 模拟独占整包输出，最后一段还在软件队列里，下一次写入才可能提交。
            self.packet_frames.map_or(0, |packet| {
                let held = self.output.lock().unwrap().len() / 2 % packet;
                (held as u64 * 1000).div_ceil(48_000)
            })
        }
        fn drain(&mut self) -> AudioResult<()> {
            if self.output_latency_ms() > 0 {
                return Err(AudioError::OutputDevice("未提交的末包".into()));
            }
            Ok(())
        }
        fn flush(&mut self) -> AudioResult<()> {
            Ok(())
        }
        fn close(&mut self) -> AudioResult<()> {
            Ok(())
        }
    }

    // 和网络缓冲器一样，先返回短块，再报告暂时缺数据或永久读错。
    struct DelayedTail(SymphoniaDecoder, Option<AudioError>);
    impl PcmSource for DelayedTail {
        fn format_info(&self) -> &crate::decoder::AudioFormatInfo {
            self.0.format_info()
        }
        fn remaining_frames(&self) -> Option<u64> {
            self.0.remaining_frames()
        }
        fn read_frames(&mut self, out: &mut Vec<f32>, max: usize) -> AudioResult<usize> {
            if self.remaining_frames() == Some(2400) {
                return self.0.read_frames(out, max.min(71));
            }
            if self.remaining_frames() == Some(2329) {
                if let Some(error) = self.1.take() {
                    out.clear();
                    return Err(error);
                }
            }
            self.0.read_frames(out, max)
        }
        fn seek_ms(&mut self, at: u64) -> AudioResult<u64> {
            self.0.seek_ms(at)
        }
        fn position_ms(&self) -> u64 {
            self.0.position_ms()
        }
    }

    enum Input {
        File,
        Buffered,
        Delayed,
        Broken,
    }
    fn render_pair(
        ext: &str,
        ms: u32,
        cancel: bool,
        mode: ReplayGainMode,
        input: Input,
    ) -> Vec<f32> {
        let output = Arc::new(Mutex::new(vec![]));
        let (tx, rx) = mpsc::channel();
        let engine = DesktopAudioEngine::with_backend(Box::new(Recorder {
            output: output.clone(),
            config: None,
            start: Some(rx),
            fail_at: None,
            packet_frames: None,
        }));
        engine.set_volume(1.0).unwrap();
        engine.set_crossfade_ms(ms).unwrap();
        engine.set_replay_gain_mode(mode).unwrap();
        let path = format!("../../testdata/seam/0.{ext}");
        match input {
            Input::File => engine.play_file_sync(path, None, None, None).unwrap(),
            Input::Buffered => {
                let source = SymphoniaDecoder::open_file(path).unwrap();
                let pcm =
                    crate::pcm_buffer::BufferedPcm::start(Box::new(source), true, Arc::default())
                        .unwrap();
                engine.load_prepared(Box::new(pcm), None, false).unwrap();
            }
            Input::Delayed | Input::Broken => {
                let error = match input {
                    Input::Delayed => AudioError::Buffering,
                    _ => AudioError::Decode("曲尾损坏".into()),
                };
                let source = DelayedTail(SymphoniaDecoder::open_file(path).unwrap(), Some(error));
                engine.load_prepared(Box::new(source), None, false).unwrap();
            }
        }
        let mut next = SymphoniaDecoder::open_file(format!("../../testdata/seam/1.{ext}")).unwrap();
        next.prime().unwrap();
        assert!(!engine.queue_next(1, Box::new(SynthAudioSource::new("test", 44100, 900))));
        assert!(engine.queue_next(2, Box::new(next)));
        assert!(!engine.transitioned(1, true));
        assert!(!engine.transitioned(2, cancel));
        tx.send(()).unwrap();
        for _ in 0..500 {
            if !engine.read_clock().2 {
                break;
            }
            thread::sleep(Duration::from_millis(2));
        }
        assert!(!engine.read_clock().2);
        assert_eq!(engine.transitioned(2, true), !cancel);
        assert!(!engine.snapshot().gapless_preloaded);
        drop(engine);
        Arc::try_unwrap(output).unwrap().into_inner().unwrap()
    }

    #[test]
    fn temporary_tail_starvation_preserves_both_streams() {
        let direct = render_pair("flac", 50, false, ReplayGainMode::Off, Input::File);
        let delayed = render_pair("flac", 50, false, ReplayGainMode::Off, Input::Delayed);
        assert_eq!(direct.len(), delayed.len());
        assert_eq!(
            direct
                .iter()
                .zip(delayed)
                .position(|(a, b)| a.to_bits() != b.to_bits()),
            None
        );
    }

    #[test]
    fn broken_tail_does_not_stop_the_already_started_song() {
        let direct = render_pair("flac", 50, false, ReplayGainMode::Off, Input::File);
        let broken = render_pair("flac", 50, false, ReplayGainMode::Off, Input::Broken);
        assert_eq!(broken.len(), direct.len());
        assert_eq!(&broken[12137 * 2..], &direct[12137 * 2..]);
    }

    fn output_failure_at_seam(partial: bool) -> DesktopAudioEngine {
        let (tx, rx) = mpsc::channel();
        let engine = DesktopAudioEngine::with_backend(Box::new(Recorder {
            output: Arc::default(),
            config: None,
            start: Some(rx),
            fail_at: Some(if partial { 12_137 + 1024 } else { 144_000 }),
            packet_frames: partial.then_some(12_137),
        }));
        if partial {
            engine.set_exclusive(true).unwrap();
            engine
                .play_file_sync("../../testdata/seam/0.flac", None, None, None)
                .unwrap();
        } else {
            engine.set_crossfade_ms(3000).unwrap();
            let wav = crate::decoder::encode_test_wav_bytes(48_000, 6000, 440.0);
            let old = SymphoniaDecoder::open_bytes(wav, Some("wav")).unwrap();
            engine.load_prepared(Box::new(old), None, false).unwrap();
        }
        assert!(engine.queue_next(7, Box::new(SynthAudioSource::new("test", 48000, 8000))));
        tx.send(()).unwrap();
        for _ in 0..2000 {
            if !engine.read_clock().2 {
                break;
            }
            thread::sleep(Duration::from_millis(2));
        }
        assert!(engine.snapshot().last_error.is_some());
        engine
    }

    #[test]
    fn resume_after_failed_three_second_fade_keeps_the_selected_source() {
        let engine = output_failure_at_seam(false);
        let selected = engine.transitioned(7, false);
        let failed = engine.read_clock();
        engine.pause_sync().unwrap();
        engine.resume_sync().unwrap();
        for _ in 0..1000 {
            if !engine.read_clock().2 {
                break;
            }
            thread::sleep(Duration::from_millis(2));
        }
        assert_eq!(engine.read_clock().1, 8000);
        assert_eq!((selected, failed), (true, (0, 8000, false)));
    }

    #[test]
    fn partial_packet_without_device_output_keeps_new_clock_at_zero() {
        let engine = output_failure_at_seam(true);
        assert!(engine.transitioned(7, true));
        assert_eq!(engine.read_clock(), (0, 8000, false));
        assert_ne!(engine.source_flags() & AWAITING_OUTPUT, 0);
    }

    #[test]
    fn unsubmitted_last_packet_cannot_advance_the_bookmark_on_eof() {
        let engine = DesktopAudioEngine::with_backend(Box::new(Recorder {
            output: Arc::default(),
            config: None,
            start: None,
            fail_at: None,
            packet_frames: Some(4096),
        }));
        engine.play_synth_sync("short", 48_000, 50).unwrap();
        for _ in 0..500 {
            if !engine.read_clock().2 {
                break;
            }
            thread::sleep(Duration::from_millis(2));
        }
        assert_eq!(engine.read_clock(), (0, 50, false));
        assert!(engine.snapshot().last_error.is_some());
    }

    #[test]
    fn first_write_error_keeps_new_identity_but_no_progress() {
        for fade in [0, 50] {
            let (tx, rx) = mpsc::channel();
            let engine = DesktopAudioEngine::with_backend(Box::new(Recorder {
                output: Arc::default(),
                config: None,
                start: Some(rx),
                fail_at: Some(12137 - fade * 48),
                packet_frames: None,
            }));
            engine.set_crossfade_ms(fade as u32).unwrap();
            engine
                .play_file_sync("../../testdata/seam/0.flac", None, None, None)
                .unwrap();
            let next = SymphoniaDecoder::open_file("../../testdata/seam/1.flac").unwrap();
            assert!(engine.queue_next(6, Box::new(next)));
            tx.send(()).unwrap();
            for _ in 0..500 {
                if !engine.read_clock().2 {
                    break;
                }
                thread::sleep(Duration::from_millis(2));
            }
            assert!(engine.snapshot().last_error.is_some());
            // 换源后不能撤回身份。失败的第一块不计进度。
            assert!(engine.transitioned(6, false), "fade={fade}");
            assert_eq!(engine.read_clock(), (0, 201, false));
        }
    }

    fn render_extended_pair(
        left: &std::path::Path,
        right: &std::path::Path,
        fade: u32,
        mode: ReplayGainMode,
    ) -> Vec<f32> {
        let output = Arc::new(Mutex::new(vec![]));
        let (tx, rx) = mpsc::channel();
        let engine = DesktopAudioEngine::with_backend(Box::new(Recorder {
            output: output.clone(),
            config: None,
            start: Some(rx),
            fail_at: None,
            packet_frames: None,
        }));
        engine.set_volume(1.0).unwrap();
        engine.set_replay_gain_mode(mode).unwrap();
        engine.set_crossfade_ms(fade).unwrap();
        let first = crate::extended::file(left, false).unwrap();
        engine.stage(first, None).unwrap();
        engine.pause_sync().unwrap();
        assert_eq!(engine.read_frame_sequence(), 0);
        assert!(!engine.read_clock().2);
        engine.resume_sync().unwrap();
        let next = crate::extended::file(right, true).unwrap();
        assert!(engine.queue_next(1, next));
        tx.send(()).unwrap();
        for _ in 0..500 {
            if !engine.read_clock().2 {
                break;
            }
            thread::sleep(Duration::from_millis(2));
        }
        assert!(engine.transitioned(1, true));
        assert!(engine.snapshot().last_error.is_none());
        drop(engine);
        Arc::try_unwrap(output).unwrap().into_inner().unwrap()
    }

    #[test]
    fn preloaded_apev2_gain_replaces_the_previous_track_gain() {
        let Some(dir) = std::env::var_os("TF_DECODE_SAMPLES") else {
            return;
        };
        let dir = std::path::Path::new(&dir);
        let mut original = SymphoniaDecoder::open_file(dir.join("tone.wav")).unwrap();
        let mut reference = Vec::new();
        assert_eq!(
            original.read_frames(&mut reference, 176400).unwrap(),
            176400
        );
        for (ext, mode, expected_gain) in [
            ("ape", ReplayGainMode::Track, 0.98 / 0.875),
            ("wv", ReplayGainMode::Album, 10f32.powf(-3.25 / 20.0)),
        ] {
            let output =
                render_extended_pair(&dir.join("0.wv"), &dir.join(format!("gain.{ext}")), 0, mode);
            let (first, second) = output.split_at(12137 * 2);
            assert_eq!(&first[2048..], &reference[2048..first.len()]);
            assert_eq!(second.len(), reference.len());
            assert!(second
                .iter()
                .zip(&reference)
                .all(|(sample, source)| (sample - source * expected_gain).abs() < 0.000001));
        }
    }

    #[test]
    fn adjacent_extended_files_reproduce_continuous_source_on_one_output() {
        let Some(dir) = std::env::var_os("TF_DECODE_SAMPLES") else {
            return;
        };
        let dir = std::path::Path::new(&dir);
        let mut original = SymphoniaDecoder::open_file(dir.join("tone.wav")).unwrap();
        let mut reference = Vec::new();
        assert_eq!(original.read_frames(&mut reference, 21804).unwrap(), 21804);
        for fade in [0, 50] {
            for (left, right) in [("ape", "wv"), ("wv", "ape")] {
                let output = render_extended_pair(
                    &dir.join(format!("0.{left}")),
                    &dir.join(format!("1.{right}")),
                    fade,
                    ReplayGainMode::Off,
                );
                let overlap = (44100 * fade / 1000) as usize;
                let seam = 12137 - overlap;
                assert_eq!(output.len(), reference.len() - overlap * 2);
                // The first 20 ms are intentionally ramped in. Verify every later sample
                // against the original continuous WAV, including both sides of the mix.
                for i in 2048..output.len() {
                    let frame = i / 2;
                    let expected = if frame < seam {
                        reference[i]
                    } else if frame < 12137 {
                        let t = (frame - seam + 1) as f32 / overlap as f32;
                        reference[i] * (1.0 - t) + reference[i + overlap * 2] * t
                    } else {
                        reference[i + overlap * 2]
                    };
                    assert_eq!(
                        output[i].to_bits(),
                        expected.to_bits(),
                        "{left} to {right}, {fade} ms, sample {i}"
                    );
                }
            }
        }
    }

    #[test]
    fn recorder_captures_right_channel_independently() {
        let mut sink = Recorder {
            output: Arc::default(),
            config: None,
            start: None,
            fail_at: None,
            packet_frames: None,
        };
        sink.write_interleaved_f32(&[0.1, -0.2, 0.3, -0.4]).unwrap();
        assert_eq!(*sink.output.lock().unwrap(), [0.1, -0.2, 0.3, -0.4]);
    }

    #[test]
    fn gapless_output_matches_decoded_samples_after_startup_ramp() {
        for ext in ["flac", "mp3", "m4a"] {
            let output = render_pair(ext, 0, false, ReplayGainMode::Off, Input::File);
            let mut expected = Vec::new();
            for i in 0..2 {
                let mut src =
                    SymphoniaDecoder::open_file(format!("../../testdata/seam/{i}.{ext}")).unwrap();
                let mut buf = Vec::new();
                src.read_frames(&mut buf, 24000).unwrap();
                expected.extend_from_slice(&buf);
            }
            assert_eq!(output.len(), 21804 * 2);
            assert!(
                output[2048..]
                    .iter()
                    .zip(&expected[2048..])
                    .all(|(a, b)| a.to_bits() == b.to_bits()),
                "{ext}"
            );
        }
    }

    #[test]
    fn range_decoder_keeps_sub_millisecond_frames_across_split_chunks() {
        let direct = render_pair("flac", 50, false, ReplayGainMode::Album, Input::File);
        let streamed = render_pair("flac", 50, false, ReplayGainMode::Album, Input::Buffered);
        assert_eq!(streamed.len(), direct.len());
        assert!(streamed
            .iter()
            .zip(direct)
            .all(|(a, b)| a.to_bits() == b.to_bits()));
    }

    #[test]
    fn overlap_uses_both_tracks_and_never_leaks_gain_or_cancelled_audio() {
        let off = render_pair("flac", 0, false, ReplayGainMode::Off, Input::File);
        let faded = render_pair("flac", 50, false, ReplayGainMode::Track, Input::File);
        let start = 12137 - 2400;
        assert_eq!(faded.len(), off.len() - 2400 * 2);
        for i in 0..2400 {
            let t = (i + 1) as f32 / 2400.0;
            for channel in 0..2 {
                let a = (start + i) * 2 + channel;
                let b = (12137 + i) * 2 + channel;
                let expected = off[a] * (0.98 / 0.8) * (1.0 - t) + off[b] * t;
                assert!((faded[a] - expected).abs() < 0.000001);
            }
        }
        assert_eq!(&faded[12137 * 2..], &off[(12137 + 2400) * 2..]);
        let cancelled = render_pair("flac", 50, true, ReplayGainMode::Off, Input::File);
        assert_eq!(&cancelled, &off[..12137 * 2]);
    }

    #[test]
    fn engine_plays_synth_updates_spectrum_seeks_and_transitions_gapless() {
        let engine = DesktopAudioEngine::start(true);
        engine.set_eq_preset(EqPreset::Bass).unwrap();
        engine.set_exclusive(true).unwrap();
        engine.play_synth("ambient_teal", 48_000, 120).unwrap();
        engine
            .preload_next_synth("jazz_piano", 48_000, 300)
            .unwrap();

        // 等待后台线程解码并跑完第一首无缝切入第二首
        thread::sleep(Duration::from_millis(80));
        let snap = engine.snapshot();
        assert_eq!(snap.share_mode, OutputShareMode::Exclusive);
        assert_eq!(snap.eq_preset, EqPreset::Bass);

        let (bars, peaks) = engine.read_spectrum();
        let total_energy: f32 = bars.iter().sum();
        assert!(total_energy > 0.1, "频谱快照应产出非零能量");
        assert!(peaks.iter().zip(bars.iter()).all(|(p, b)| *p >= *b - 1e-4));

        engine.seek_ms(100).unwrap();
        thread::sleep(Duration::from_millis(20));
        engine.pause().unwrap();
        thread::sleep(Duration::from_millis(20));
        let (_, _, playing) = engine.read_clock();
        assert!(!playing);
    }

    #[test]
    fn play_file_sync_reports_error_for_missing_path_and_play_synth_sync_succeeds() {
        let engine = DesktopAudioEngine::start(true);
        let err = engine.play_file_sync("sandbox-cache://not-a-real-file", None, None, None);
        assert!(err.is_err(), "不存在的路径必须同步返回错误而非静默吞错");

        engine
            .play_synth_sync("ambient_teal", 48_000, 1_500)
            .unwrap();
        let (_, dur, playing) = engine.read_clock();
        assert!(playing);
        assert_eq!(dur, 1_500);

        engine.pause_sync().unwrap();
        let (_, _, playing_after_pause) = engine.read_clock();
        assert!(!playing_after_pause);
    }

    #[test]
    fn duration_becomes_the_real_one_when_the_song_ends_early() {
        // 文件头声明 4 秒，实际只有 1 秒、510 毫秒或 10 毫秒（比输出延迟还短）
        for real_ms in [1_000, 510, 10] {
            ends_at_the_real_duration(real_ms);
        }
    }

    fn ends_at_the_real_duration(real_ms: u32) {
        let (rate, real, declared) = (8_000u32, 8 * 2 * real_ms, 8_000u32 * 2 * 4);
        let mut wav = Vec::new();
        wav.extend(b"RIFF");
        wav.extend((36 + declared).to_le_bytes());
        wav.extend(b"WAVEfmt ");
        wav.extend(16u32.to_le_bytes());
        wav.extend(1u16.to_le_bytes());
        wav.extend(1u16.to_le_bytes());
        wav.extend(rate.to_le_bytes());
        wav.extend((rate * 2).to_le_bytes());
        wav.extend(2u16.to_le_bytes());
        wav.extend(16u16.to_le_bytes());
        wav.extend(b"data");
        wav.extend(declared.to_le_bytes());
        wav.resize(wav.len() + real as usize, 0);
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("short.wav");
        std::fs::write(&path, wav).unwrap();

        let engine = DesktopAudioEngine::start(true);
        engine
            .play_file_sync(path.to_str().unwrap(), None, None, None)
            .unwrap();
        assert_eq!(engine.read_clock().1, 4_000);
        for _ in 0..500 {
            if !engine.read_clock().2 {
                break;
            }
            thread::sleep(Duration::from_millis(10));
        }
        let (position, duration, playing) = engine.read_clock();
        assert!(!playing);
        assert_eq!(duration, position);
        assert_eq!(position, u64::from(real_ms));
    }
}
