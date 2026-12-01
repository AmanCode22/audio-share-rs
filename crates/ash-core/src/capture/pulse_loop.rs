//! Linux system-output capture via PulseAudio / PipeWire-Pulse monitor source.
//!
//! CPAL's default input is typically a microphone, NOT desktop loopback.
//! `parec` on the default output sink's `.monitor` gives actual system audio.
//! The dependency is only a child process, no fragile native audio FFI.
use std::io::Read;
use std::process::{Child, Command, Stdio};
use std::sync::mpsc::Sender;
use std::thread::JoinHandle;

use anyhow::{bail, Context, Result};

use crate::capture::{Capturer, PcmChunk};
use crate::protocol::{AudioFormat, Encoding};

pub struct PulseLoopCapturer {
    format: AudioFormat,
    monitor: String,
    child: Option<Child>,
    reader: Option<JoinHandle<()>>,
}

impl PulseLoopCapturer {
    pub fn new(encoding: Encoding) -> Result<Self> {
        let output = Command::new("pactl")
            .arg("get-default-sink")
            .output()
            .context("pactl not installed (install pulseaudio-utils / pulseaudio-tools)")?;
        if !output.status.success() {
            bail!("pactl could not read the default PipeWire/PulseAudio sink");
        }
        let sink = String::from_utf8(output.stdout)
            .context("invalid sink name from pactl")?
            .trim()
            .to_owned();
        if sink.is_empty() {
            bail!("there is no default audio sink");
        }
        Command::new("parec")
            .arg("--version")
            .output()
            .context("parec is missing (install PulseAudio utilities for PipeWire/PulseAudio)")?;
        Ok(Self {
            format: AudioFormat::new(encoding, 2, 48000),
            monitor: format!("{sink}.monitor"),
            child: None,
            reader: None,
        })
    }
}
impl Capturer for PulseLoopCapturer {
    fn format(&self) -> AudioFormat {
        self.format
    }

    fn start(&mut self, output: Sender<PcmChunk>) -> Result<()> {
        if self.child.is_some() {
            bail!("capture already started");
        }
        let pcm_format = match self.format.encoding {
            Encoding::S16Le => "s16le",
            Encoding::F32Le => "float32le",
        };
        let mut child = Command::new("parec")
            .args([
                "--raw",
                // Request low latency from PipeWire-Pulse/PulseAudio.
                // The server may negotiate a larger value if necessary.
                "--latency-msec=20",
                "--device",
                &self.monitor,
                "--format",
                pcm_format,
                "--rate",
                "48000",
                "--channels",
                "2",
            ])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .context("starting parec for system audio loopback")?;
        let mut stdout = child.stdout.take().context("capture stdout missing")?;
        let thread = std::thread::Builder::new()
            .name("ash-pulse-loop".into())
            .spawn(move || {
                let mut chunk = vec![0u8; 8192];
                loop {
                    match stdout.read(&mut chunk) {
                        Ok(0) => break,
                        Ok(n) => {
                            if output.send(chunk[..n].to_vec()).is_err() {
                                break;
                            }
                        }
                        Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                        Err(e) => {
                            tracing::warn!("audio monitor read failed: {e}");
                            break;
                        }
                    }
                }
            });
        match thread {
            Ok(t) => {
                self.child = Some(child);
                self.reader = Some(t);
                Ok(())
            }
            Err(e) => {
                let _ = child.kill();
                let _ = child.wait();
                Err(e).context("capture thread")
            }
        }
    }

    fn stop(&mut self) {
        if let Some(mut child) = self.child.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
        if let Some(thread) = self.reader.take() {
            let _ = thread.join();
        }
    }
}
impl Drop for PulseLoopCapturer {
    fn drop(&mut self) {
        self.stop();
    }
}
