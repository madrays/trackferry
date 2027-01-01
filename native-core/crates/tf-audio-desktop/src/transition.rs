use crate::decoder::PcmSource;
use crate::dsp::{ReplayGainLimiter, ReplayGainMode};
use crate::error::{AudioError, AudioResult};
use crate::tags::ReplayGain;

// 撤销和实际接管在同一把锁下判定。锁内不探测文件、不解码、不等声卡。
#[derive(Default)]
pub(crate) struct NextSlot {
    pub pending: Option<(u64, Box<dyn PcmSource>)>,
    pub writing: Option<u64>,
    pub started: u64,
}

impl NextSlot {
    pub fn ready(&self, current: &dyn PcmSource) -> bool {
        self.pending.as_ref().is_some_and(|(_, next)| {
            let a = current.format_info();
            let b = next.format_info();
            a.sample_rate == b.sample_rate && a.channels == b.channels
        })
    }

    // 不把估计的剩余时长拿来截断纯无缝的尾部。只有开淡化才提前交接。
    pub fn frames_before_mix(&self, current: &dyn PcmSource, ms: u32) -> Option<(u64, u64)> {
        if ms == 0 || !self.ready(current) {
            return None;
        }
        let remaining = current.remaining_frames()?;
        let next = self.pending.as_ref()?.1.remaining_frames()?;
        let fade = (current.format_info().sample_rate as u64 * ms as u64 / 1000).min(next / 2);
        (fade > 0 && remaining > 0).then_some((remaining.saturating_sub(fade), remaining.min(fade)))
    }
}

pub(crate) struct Overlap {
    pub source: Box<dyn PcmSource>,
    pub tags: ReplayGain,
    pub total: u64,
    pub done: u64,
    pub tail: Vec<f32>,
}

impl Overlap {
    // 先取旧曲，按已取得的帧数读取新曲。任一侧暂时没有数据时，把 Buffering
    // 交回工作循环，保留已有采样和包络进度，仍可响应暂停、拖动与停止。
    pub fn read(
        &mut self,
        next: &mut dyn PcmSource,
        out: &mut Vec<f32>,
        max: usize,
    ) -> AudioResult<usize> {
        if self.tail.is_empty() {
            let count = max.min((self.total - self.done) as usize);
            match self.source.read_frames(&mut self.tail, count) {
                Err(AudioError::Buffering) => return Err(AudioError::Buffering),
                // 只有旧曲已结束或确实损坏才停止叠加，已经接管的新曲继续播放。
                Ok(0) | Err(_) => {
                    self.done = self.total;
                    return next.read_frames(out, max);
                }
                Ok(_) => {}
            }
        }
        let channels = self.source.format_info().channels.max(1) as usize;
        next.read_frames(out, max.min(self.tail.len() / channels))
    }

    pub fn mix(
        &mut self,
        samples: &mut [f32],
        gain: &ReplayGainLimiter,
        mode: ReplayGainMode,
    ) -> bool {
        let channels = self.source.format_info().channels.max(1) as usize;
        let old = self.tags.limiter(mode).linear_gain();
        let new = gain.linear_gain();
        if self.done == self.total {
            for sample in samples {
                *sample *= new;
            }
            return true;
        }
        for (frame, previous) in samples
            .chunks_exact_mut(channels)
            .zip(self.tail.chunks_exact(channels))
        {
            self.done += 1;
            let t = self.done as f32 / self.total as f32;
            for (s, prev) in frame.iter_mut().zip(previous) {
                *s = *prev * old * (1.0 - t) + *s * new * t;
            }
        }
        self.tail.drain(..samples.len());
        self.done == self.total
    }
}
