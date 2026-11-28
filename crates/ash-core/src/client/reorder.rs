//! Bounded, wrap-safe UDP packet reordering.
//!
//! Network packets are not sample frames. Reorder BEFORE pushing PCM into the
//! playback queue; do not infer packet loss from a temporary sequence gap.
//! This buffer is deliberately small (defaults to 8 packets) so bursts don't
//! turn into seconds of stale audio. It does NOT conceal loss or do PLC.
use std::collections::HashMap;
use std::time::{Duration, Instant};

pub struct ReorderBuffer {
    next: Option<u32>,
    waiting: HashMap<u32, Vec<u8>>,
    gap_since: Option<Instant>,
    window: usize,
    wait: Duration,
    lost: u64,
    discarded: u64,
}

impl ReorderBuffer {
    pub fn new(window: usize, wait: Duration) -> Self {
        Self {
            next: None,
            waiting: HashMap::new(),
            gap_since: None,
            window: window.clamp(2, 64),
            wait,
            lost: 0,
            discarded: 0,
        }
    }

    pub fn lost(&self) -> u64 {
        self.lost
    }
    pub fn discarded(&self) -> u64 {
        self.discarded
    }

    /// Supply a datagram. Returned packets are in playback order.
    pub fn push(&mut self, seq: u32, pcm: &[u8]) -> Vec<(u32, Vec<u8>)> {
        if self.next.is_none() {
            self.next = Some(seq);
        }
        let expected = self.next.unwrap();
        let distance = seq.wrapping_sub(expected);
        if distance >= 0x8000_0000 {
            self.discarded += 1; // already delivered, or repeated
            return vec![];
        }
        if distance > 2048 {
            // A discontinuity is not 2 billion lost audio packets.
            self.lost += self.waiting.len() as u64;
            self.waiting.clear();
            self.next = Some(seq);
            self.gap_since = None;
        }
        if self.waiting.insert(seq, pcm.to_vec()).is_some() {
            self.discarded += 1;
        }
        let mut out = self.drain_ready();
        if self.waiting.len() >= self.window {
            out.extend(self.skip_gap());
        }
        out
    }

    /// Called by a ~10ms timer even when no new datagrams arrive.
    pub fn tick(&mut self) -> Vec<(u32, Vec<u8>)> {
        match self.gap_since {
            Some(t) if t.elapsed() >= self.wait => self.skip_gap(),
            _ => vec![],
        }
    }

    fn drain_ready(&mut self) -> Vec<(u32, Vec<u8>)> {
        let mut out = Vec::new();
        while let Some(expected) = self.next {
            let Some(data) = self.waiting.remove(&expected) else {
                break;
            };
            out.push((expected, data));
            self.next = Some(expected.wrapping_add(1));
        }
        if self.waiting.is_empty() {
            self.gap_since = None;
        } else if self.gap_since.is_none() {
            self.gap_since = Some(Instant::now());
        }
        out
    }

    fn skip_gap(&mut self) -> Vec<(u32, Vec<u8>)> {
        let Some(expected) = self.next else {
            return vec![];
        };
        let Some((seq, distance)) = self
            .waiting
            .keys()
            .map(|&seq| (seq, seq.wrapping_sub(expected)))
            .filter(|(_, diff)| *diff < 0x8000_0000)
            .min_by_key(|(_, diff)| *diff)
        else {
            return vec![];
        };
        self.lost += distance as u64;
        self.next = Some(seq);
        self.gap_since = None;
        self.drain_ready()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn b() -> ReorderBuffer {
        ReorderBuffer::new(4, Duration::from_millis(0))
    }
    fn sequences(v: Vec<(u32, Vec<u8>)>) -> Vec<u32> {
        v.into_iter().map(|x| x.0).collect()
    }

    #[test]
    fn reorders_without_falsely_counting_loss() {
        let mut r = b();
        assert_eq!(sequences(r.push(10, b"a")), vec![10]);
        assert!(r.push(12, b"c").is_empty());
        assert_eq!(sequences(r.push(11, b"b")), vec![11, 12]);
        assert_eq!(r.lost(), 0);
    }
    #[test]
    fn gap_expires_and_late_packet_is_discarded() {
        let mut r = b();
        r.push(50, b"a");
        assert!(r.push(52, b"c").is_empty());
        assert_eq!(sequences(r.tick()), vec![52]);
        assert_eq!(r.lost(), 1);
        assert!(r.push(51, b"b").is_empty());
        assert_eq!(r.discarded(), 1);
    }
    #[test]
    fn handles_u32_wraparound() {
        let mut r = b();
        assert_eq!(sequences(r.push(u32::MAX, b"a")), vec![u32::MAX]);
        r.push(1, b"c");
        assert_eq!(sequences(r.push(0, b"b")), vec![0, 1]);
        assert_eq!(r.lost(), 0);
    }
    #[test]
    fn bounded_window_forces_forward_progress() {
        let mut r = ReorderBuffer::new(2, Duration::from_secs(3));
        r.push(1, b"a");
        r.push(3, b"c");
        assert_eq!(sequences(r.push(4, b"d")), vec![3, 4]);
        assert_eq!(r.lost(), 1);
    }
    #[test]
    fn duplicate_is_not_a_second_sample() {
        let mut r = b();
        r.push(1, b"a");
        assert!(r.push(1, b"a").is_empty());
        assert_eq!(r.discarded(), 1);
    }
}
