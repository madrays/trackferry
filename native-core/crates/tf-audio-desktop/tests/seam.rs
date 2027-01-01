use tf_audio_desktop::decoder::{PcmSource, SymphoniaDecoder};
use tf_audio_desktop::dsp::ReplayGainMode;

fn source(i: usize, ext: &str) -> SymphoniaDecoder {
    SymphoniaDecoder::open_file(format!("../../testdata/seam/{i}.{ext}")).unwrap()
}

const CUT: usize = 12137;
fn decode_pair(ext: &str) -> Vec<f32> {
    let mut joined = Vec::new();
    for (index, frames) in [CUT, 9667].into_iter().enumerate() {
        let mut src = source(index, ext);
        let start = joined.len();
        let mut block = Vec::new();
        while src.read_frames(&mut block, 353).unwrap() > 0 {
            joined.extend_from_slice(&block);
        }
        assert_eq!(joined.len() - start, frames * 2, "{ext} {index}");
        assert_eq!(src.position_ms(), src.format_info().duration_ms);
        assert_eq!(src.seek_ms(0).unwrap(), 0);
        assert_eq!(
            src.read_frames(&mut block, frames + 2048).unwrap(),
            frames,
            "{ext} rewind"
        );
    }
    joined
}

fn continuous(joined: &[f32], ext: &str) -> bool {
    // 每侧各算 512 帧，避免前一首正常的部分稀释下一首相位偏移。逐声道比较。
    let limit = if ext == "flac" { 0.00002 } else { 0.015 };
    (0..2).all(|ch| {
        let step = (joined[CUT * 2 + ch] - joined[(CUT - 1) * 2 + ch]).abs();
        step < 0.08
            && [CUT - 512, CUT].into_iter().all(|start| {
                let mse = (start..start + 512)
                    .map(|i| {
                        let expected = 16000.0 / 32768.0
                            * (std::f64::consts::TAU * 111.0 * i as f64 / CUT as f64).sin();
                        (joined[i * 2 + ch] as f64 - expected).powi(2)
                    })
                    .sum::<f64>()
                    / 512.0;
                let rms = mse.sqrt();
                eprintln!(
                    "{ext}: channel={ch} start={start} seam_step={step:.6} rms_error={rms:.6}"
                );
                rms < limit
            })
    })
}

#[test]
fn exact_frame_counts_and_continuous_phase_across_independent_encodes() {
    for ext in ["m4a", "mp3", "flac"] {
        assert!(continuous(&decode_pair(ext), ext));
    }
}

#[test]
fn detect_a_shift_on_either_side_of_the_stereo_pair() {
    for ext in ["m4a", "mp3", "flac"] {
        let data = decode_pair(ext);
        for ch in 0..2 {
            for shift in [-2isize, -1, 1, 2] {
                let mut bad = data.clone();
                for i in CUT..CUT + 512 {
                    bad[i * 2 + ch] = data[i.checked_add_signed(shift).unwrap() * 2 + ch];
                }
                assert!(!continuous(&bad, ext), "{ext} channel {ch} offset {shift}");
            }
        }
    }
}

#[test]
fn embedded_tags_and_peak_are_per_track() {
    for ext in ["flac", "mp3"] {
        let tags = source(0, ext).replay_gain();
        assert_eq!(tags.track, Some(6.0), "{ext}: {tags:?}");
        assert_eq!(tags.limiter(ReplayGainMode::Off).linear_gain(), 1.0);
        assert_eq!(
            tags.limiter(ReplayGainMode::Track).linear_gain(),
            0.98 / 0.8
        );
        assert_eq!(
            tags.limiter(ReplayGainMode::Album).linear_gain(),
            10f32.powf(-3.5 / 20.0)
        );
        assert_eq!(
            source(1, ext)
                .replay_gain()
                .limiter(ReplayGainMode::Track)
                .linear_gain(),
            1.0
        );
    }
}
