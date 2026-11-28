//! Continuous phase-preserving linear-interpolation resampler.
//!
//! For production studio-grade quality, a band-limited resampler can replace
//! this module later. The key correctness property here is that breaking a
//! stream into arbitrary chunks does not change its output.

pub struct LinearResampler {
    channels: usize,
    step: f64,
    next_output: f64,
    frames_seen: u64,
    previous: Vec<f32>,
}

impl LinearResampler {
    pub fn new(channels: usize, in_rate: u32, out_rate: u32) -> Self {
        let channels = channels.max(1);
        Self {
            channels,
            step: in_rate.max(1) as f64 / out_rate.max(1) as f64,
            next_output: 0.0,
            frames_seen: 0,
            previous: vec![0.0; channels],
        }
    }

    pub fn process(&mut self, input: &[f32]) -> Vec<f32> {
        let ch = self.channels;
        let n = input.len() / ch;
        if n == 0 {
            return Vec::new();
        }
        let first = self.frames_seen;
        let last = first + n as u64 - 1;
        let mut out = Vec::with_capacity(((n as f64 / self.step).ceil() as usize + 2) * ch);
        while self.next_output <= last as f64 {
            let low = self.next_output.floor() as u64;
            let high = low + 1;
            if high > last && self.next_output > low as f64 {
                break;
            }
            let frac = (self.next_output - low as f64) as f32;
            for c in 0..ch {
                let a = if low < first {
                    self.previous[c]
                } else {
                    input[(low - first) as usize * ch + c]
                };
                let b = if high <= last {
                    input[(high - first) as usize * ch + c]
                } else {
                    a
                };
                out.push(a + (b - a) * frac);
            }
            self.next_output += self.step;
        }
        self.previous.copy_from_slice(&input[(n - 1) * ch..n * ch]);
        self.frames_seen += n as u64;
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn split_and_single_chunk_match() {
        for (input_rate, output_rate, channels) in
            [(48000, 44100, 2), (44100, 48000, 1), (48000, 96000, 6)]
        {
            let input: Vec<f32> = (0..4200 * channels)
                .map(|i| ((i as f32 * 0.01).sin()))
                .collect();
            let mut single = LinearResampler::new(channels, input_rate, output_rate);
            let expected = single.process(&input);
            let mut streaming = LinearResampler::new(channels, input_rate, output_rate);
            let mut actual = Vec::new();
            let mut start = 0;
            while start < input.len() {
                let end = (start + 47 * channels).min(input.len());
                actual.extend(streaming.process(&input[start..end]));
                start = end;
            }
            assert_eq!(
                expected.len(),
                actual.len(),
                "size mismatch for {input_rate}->{output_rate}"
            );
            for (&a, &b) in expected.iter().zip(actual.iter()) {
                assert!((a - b).abs() < 1e-5, "{a} vs {b}");
            }
        }
    }

    #[test]
    fn rate_48000_to_44100() {
        let mut r = LinearResampler::new(2, 48000, 44100);
        let out = r.process(&vec![0.0f32; 4800 * 2]);
        assert!((out.len() / 2).abs_diff(4410) < 4);
    }

    #[test]
    fn constant_signal_is_unchanged() {
        let mut r = LinearResampler::new(1, 44100, 48000);
        let out = r.process(&vec![0.5; 4410]);
        assert!(out.iter().all(|v| (*v - 0.5).abs() < 1e-6));
    }
}
