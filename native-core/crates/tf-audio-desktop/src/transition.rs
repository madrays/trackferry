use crate::decoder::PcmSource;
use crate::dsp::{ReplayGainLimiter, ReplayGainMode};
use crate::tags::ReplayGain;

// 撤销和实际接管在同一把锁下判定。锁内不探测文件、不解码、不等声卡。
#[derive(Default)]
pub(crate) struct NextSlot {
    pub pending: Option<(u64, Box<dyn PcmSource>)>,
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
    // 每帧共用一对互补系数。先分别应用增益，再进同一条 EQ、音量和限幅链路。
    pub fn mix(
        &mut self,
        samples: &mut [f32],
        gain: &ReplayGainLimiter,
        mode: ReplayGainMode,
    ) -> bool {
        let channels = self.source.format_info().channels.max(1) as usize;
        let count = (samples.len() / channels).min((self.total - self.done) as usize);
        let old = self.tags.limiter(mode).linear_gain();
        let new = gain.linear_gain();
        // 淡化起点可能落在一个网络解码块中间。先读完这个块，再取后续块，短读不等于曲终。
        let mut mixed = 0;
        while mixed < count {
            let read = self
                .source
                .read_frames(&mut self.tail, count - mixed)
                .unwrap_or(0);
            if read == 0 {
                break;
            }
            for (i, frame) in samples[mixed * channels..(mixed + read) * channels]
                .chunks_exact_mut(channels)
                .enumerate()
            {
                let t = (self.done + i as u64 + 1) as f32 / self.total as f32;
                for (j, s) in frame.iter_mut().enumerate() {
                    *s = self.tail[i * channels + j] * old * (1.0 - t) + *s * new * t;
                }
            }
            mixed += read;
            self.done += read as u64;
        }
        for sample in &mut samples[mixed * channels..] {
            *sample *= new;
        }
        self.done == self.total || mixed < count
    }
}
