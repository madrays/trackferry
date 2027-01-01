use tf_audio_desktop::decoder::{PcmSource, SymphoniaDecoder};
use tf_audio_desktop::dsp::ReplayGainMode;

fn source(i: usize, ext: &str) -> SymphoniaDecoder {
    SymphoniaDecoder::open_file(format!("../../testdata/seam/{i}.{ext}")).unwrap()
}

#[test]
fn exact_frame_counts_and_continuous_phase_across_independent_encodes() {
    for ext in ["m4a", "mp3", "flac"] {
        let mut joined = Vec::new();
        for (index, frames) in [12137, 9667].into_iter().enumerate() {
            let mut src = source(index, ext);
            let mut data = Vec::new();
            let mut block = Vec::new();
            while src.read_frames(&mut block, 353).unwrap() > 0 {
                data.extend(block.iter().step_by(2).copied());
            }
            assert_eq!(data.len(), frames, "{ext} {index}");
            assert_eq!(src.position_ms(), src.format_info().duration_ms);
            assert_eq!(src.seek_ms(0).unwrap(), 0);
            assert_eq!(
                src.read_frames(&mut block, frames + 2048).unwrap(),
                frames,
                "{ext} rewind"
            );
            joined.extend(data);
        }
        let cut = 12137;
        let mse = (cut - 512..cut + 512)
            .map(|i| {
                let expected = 16000.0 / 32768.0
                    * (std::f64::consts::TAU * 111.0 * i as f64 / cut as f64).sin();
                (joined[i] as f64 - expected).powi(2)
            })
            .sum::<f64>()
            / 1024.0;
        let step = (joined[cut] - joined[cut - 1]).abs();
        eprintln!(
            "{ext}: samples={} seam_step={step:.6} rms_error={:.6}",
            joined.len(),
            mse.sqrt()
        );
        assert!(mse.sqrt() < if ext == "flac" { 0.00002 } else { 0.04 });
        assert!(step < 0.08);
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
