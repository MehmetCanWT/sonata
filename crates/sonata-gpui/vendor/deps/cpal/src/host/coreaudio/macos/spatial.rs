//! Output streams that play through AVFoundation rather than an AudioUnit.
//!
//! macOS offers Spatialize Stereo and head tracking only to audio that reaches it through
//! AVFoundation. A stream built from a device set
//! [`with_spatial_audio`](super::Device::with_spatial_audio) feeds its data callback into an
//! `AVSampleBufferAudioRenderer` driven by a render synchronizer, and keeps a little more audio
//! queued ahead of the synchronizer's clock than the device takes to play it out.

use std::{
    mem,
    ptr::{null, null_mut, NonNull},
    sync::{
        atomic::{AtomicBool, AtomicI64, Ordering},
        mpsc::{self, Receiver, RecvTimeoutError, Sender, SyncSender},
        Arc, Mutex,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

use block2::RcBlock;
use objc2::{
    rc::{autoreleasepool, Retained},
    runtime::{AnyObject, ProtocolObject},
};
use objc2_av_foundation::{
    AVAudioSpatializationFormats, AVQueuedSampleBufferRendering as _,
    AVQueuedSampleBufferRenderingStatus, AVSampleBufferAudioRenderer,
    AVSampleBufferAudioRendererOutputConfigurationDidChangeNotification,
    AVSampleBufferAudioRendererWasFlushedAutomaticallyNotification,
    AVSampleBufferRenderSynchronizer,
};
use objc2_core_audio::{
    kAudioDevicePropertyBufferFrameSize, kAudioDevicePropertyLatency,
    kAudioDevicePropertySafetyOffset, kAudioObjectPropertyElementMain,
    kAudioObjectPropertyScopeGlobal, kAudioObjectPropertyScopeOutput, AudioDeviceID,
    AudioObjectGetPropertyData, AudioObjectPropertyAddress, AudioObjectPropertyScope,
    AudioObjectPropertySelector,
};
use objc2_core_foundation::CFRetained;
use objc2_core_media::{
    kCMBlockBufferAssureMemoryNowFlag, CMAudioFormatDescriptionCreate,
    CMAudioSampleBufferCreateWithPacketDescriptions, CMBlockBuffer, CMFormatDescription,
    CMSampleBuffer, CMTime, CMTimeRoundingMethod,
};
use objc2_foundation::{NSNotification, NSNotificationCenter, NSObjectProtocol, NSString};

use super::{
    asbd_from_config, device::get_io_buffer_frame_size_range, host_time_to_stream_instant,
    DefaultOutputMonitor, Device, DisconnectManager, Monitor, Stream, StreamInner,
};
use crate::{
    host::{emit_error, equilibrium::fill_equilibrium, frames_to_duration, try_emit_error},
    traits::DeviceTrait,
    BufferSize, Data, Error, ErrorKind, FrameCount, OutputCallbackInfo, OutputStreamTimestamp,
    SampleFormat, SampleRate, StreamConfig, SupportedBufferSize,
};

/// How much audio the queue holds beyond the device's own latency, so a late wake-up of the
/// feeding thread is never heard.
const MARGIN: Duration = Duration::from_millis(50);
/// The most audio the queue grows to after underruns.
const LONGEST_LEAD: Duration = Duration::from_secs(1);
/// How long the renderer may refuse audio while playing before the stream reports it broken.
const STALL: Duration = Duration::from_secs(2);
/// The buffer a stream with `BufferSize::Default` fills when the device does not report its own.
const DEFAULT_FRAMES: usize = 512;

type DataCallback = Box<dyn FnMut(&mut Data, &OutputCallbackInfo) + Send>;
type ErrorCallback = Arc<Mutex<dyn FnMut(Error) + Send>>;

/// Whether this macOS lets AVFoundation spatialize a renderer's audio, which it does from 12 on.
pub(super) fn available() -> bool {
    objc2::available!(macos = 12.0)
}

/// Builds a stream that plays through AVFoundation on `device`, or on the system default output
/// while `device` is the default, following it as it changes.
pub(super) fn build<D, E>(
    device: &Device,
    config: StreamConfig,
    sample_format: SampleFormat,
    data_callback: D,
    error_callback: E,
) -> Result<Stream, Error>
where
    D: FnMut(&mut Data, &OutputCallbackInfo) + Send + 'static,
    E: FnMut(Error) + Send + 'static,
{
    let frames = buffer_frames(device.audio_device_id, config.buffer_size)?;
    let uid = match device.is_default_output {
        true => None,
        false => Some(DeviceTrait::id(device)?.id().to_owned()),
    };
    let lead = Arc::new(AtomicI64::new(lead_frames(
        device.audio_device_id,
        frames,
        config.sample_rate,
    )));
    let error_callback: ErrorCallback = Arc::new(Mutex::new(error_callback));
    let feed = Feed {
        data_callback: Box::new(data_callback),
        error_callback: error_callback.clone(),
        sample_format,
        channels: config.channels as usize,
        frames,
        rate: config.sample_rate,
        lead: lead.clone(),
    };

    let (commands, receiver) = mpsc::channel();
    let (opened_tx, opened) = mpsc::sync_channel(1);
    let worker = thread::Builder::new()
        .name("cpal-coreaudio-spatial".into())
        .spawn(move || {
            promote_thread();
            let renderer =
                autoreleasepool(|_| Renderer::new(uid.as_deref(), config, sample_format));
            match renderer {
                Ok(renderer) => {
                    let _ = opened_tx.send(Ok(()));
                    renderer.run(feed, receiver);
                }
                Err(err) => {
                    let _ = opened_tx.send(Err(err));
                }
            }
        })
        .map_err(|e| {
            Error::with_message(
                ErrorKind::ResourceExhausted,
                format!("Failed to spawn spatial output thread: {e}"),
            )
        })?;
    opened.recv().map_err(|_| {
        Error::with_message(
            ErrorKind::StreamInvalidated,
            "spatial output thread terminated unexpectedly",
        )
    })??;

    let output = Output {
        commands,
        worker: Some(worker),
        frames,
        rate: config.sample_rate,
        lead,
    };
    let inner = Arc::new(Mutex::new(StreamInner {
        playing: false,
        output: super::Output::Spatial(output),
        _device_id: device.audio_device_id,
        _loopback_device: None,
    }));
    let weak_inner = Arc::downgrade(&inner);
    let monitor: Box<dyn Monitor> = match device.is_default_output {
        true => Box::new(DefaultOutputMonitor::new(weak_inner, error_callback, None)?),
        false => Box::new(DisconnectManager::new(
            device.audio_device_id,
            weak_inner,
            error_callback,
        )?),
    };
    let stream = Stream::new(inner, monitor);
    stream.signal_ready();
    Ok(stream)
}

/// The control side of a spatial stream. The renderer itself lives on the stream's feeding
/// thread, which these calls reach through a channel.
pub(super) struct Output {
    commands: Sender<Command>,
    worker: Option<JoinHandle<()>>,
    frames: usize,
    rate: SampleRate,
    /// How many frames the feeding thread keeps queued ahead of the synchronizer's clock.
    lead: Arc<AtomicI64>,
}

impl Output {
    pub(super) fn play(&self) -> Result<(), Error> {
        self.send(Command::Play)
    }

    /// Returns once the feeding thread has stopped calling the data callback, as stopping an
    /// AudioUnit does. Called on the feeding thread itself, from a callback, it cannot wait and
    /// returns at once.
    pub(super) fn pause(&self) -> Result<(), Error> {
        let (done, paused) = mpsc::sync_channel(1);
        self.send(Command::Pause(done))?;
        let on_worker = self
            .worker
            .as_ref()
            .is_some_and(|worker| worker.thread().id() == thread::current().id());
        if !on_worker {
            // a feeding thread that ends on an error drops the pause unanswered
            let _ = paused.recv();
        }
        Ok(())
    }

    /// The number of frames each call of the data callback fills.
    pub(super) fn buffer_size(&self) -> FrameCount {
        self.frames as FrameCount
    }

    /// Sizes the queue for `device`, which the system default output has just moved to. The
    /// renderer follows the default by itself.
    pub(super) fn follow(&self, device: AudioDeviceID) {
        self.lead.store(
            lead_frames(device, self.frames, self.rate),
            Ordering::Relaxed,
        );
    }

    fn send(&self, command: Command) -> Result<(), Error> {
        self.commands.send(command).map_err(|_| {
            Error::with_message(ErrorKind::StreamInvalidated, "spatial output has stopped")
        })
    }
}

impl Drop for Output {
    fn drop(&mut self) {
        let _ = self.commands.send(Command::Stop);
        if let Some(worker) = self.worker.take() {
            let _ = worker.join();
        }
    }
}

/// What the stream's handle asks of its feeding thread. A pause is answered on its sender once
/// the thread has stopped feeding.
enum Command {
    Play,
    Pause(SyncSender<()>),
    Stop,
}

/// Everything the feeding thread needs to fill buffers, apart from the renderer.
struct Feed {
    data_callback: DataCallback,
    error_callback: ErrorCallback,
    sample_format: SampleFormat,
    channels: usize,
    frames: usize,
    rate: SampleRate,
    lead: Arc<AtomicI64>,
}

/// Where the feeding thread is on the synchronizer's timeline.
struct Timeline {
    playing: bool,
    /// The presentation frame of the next buffer to enqueue.
    next: i64,
    /// When the renderer last took a buffer.
    fed: Instant,
}

/// The AVFoundation objects of one stream. They stay on the thread that made them.
struct Renderer {
    audio: Retained<AVSampleBufferAudioRenderer>,
    clock: Retained<AVSampleBufferRenderSynchronizer>,
    format: CFRetained<CMFormatDescription>,
    /// Set from any thread when the renderer drops what it holds, after a route change or a new
    /// output configuration.
    flushed: Arc<AtomicBool>,
    observers: Vec<Retained<ProtocolObject<dyn NSObjectProtocol>>>,
    rate: i32,
}

impl Renderer {
    /// Makes a renderer pinned to the device with `uid`, or following the system default when
    /// `uid` is `None`, that may spatialize any channel layout.
    fn new(
        uid: Option<&str>,
        config: StreamConfig,
        sample_format: SampleFormat,
    ) -> Result<Self, Error> {
        let format = format_description(config, sample_format)?;
        let flushed = Arc::new(AtomicBool::new(false));
        unsafe {
            let audio = AVSampleBufferAudioRenderer::new();
            if let Some(uid) = uid {
                audio.setAudioOutputDeviceUniqueID(Some(&NSString::from_str(uid)));
            }
            audio.setAllowedAudioSpatializationFormats(
                AVAudioSpatializationFormats::MonoStereoAndMultichannel,
            );
            let clock = AVSampleBufferRenderSynchronizer::new();
            // The feeding thread keeps the queue full against the clock, so the clock must run
            // from the moment it is started rather than wait until the renderer judges its queue
            // sufficient.
            clock.setDelaysRateChangeUntilHasSufficientMediaData(false);
            clock.addRenderer(ProtocolObject::from_ref(&*audio));

            let center = NSNotificationCenter::defaultCenter();
            let object: &AnyObject = &audio;
            let observers = [
                AVSampleBufferAudioRendererWasFlushedAutomaticallyNotification,
                AVSampleBufferAudioRendererOutputConfigurationDidChangeNotification,
            ]
            .into_iter()
            .map(|name| {
                let flushed = flushed.clone();
                let block = RcBlock::new(move |_: NonNull<NSNotification>| {
                    flushed.store(true, Ordering::Release);
                });
                center.addObserverForName_object_queue_usingBlock(
                    Some(name),
                    Some(object),
                    None,
                    &block,
                )
            })
            .collect();

            Ok(Self {
                audio,
                clock,
                format,
                flushed,
                observers,
                rate: config.sample_rate as i32,
            })
        }
    }

    /// Feeds the renderer and answers the stream's commands until the stream is dropped or
    /// fails. A failure is reported once the thread has stopped taking commands, so a command
    /// sent after it answers `StreamInvalidated`.
    fn run(&self, mut feed: Feed, commands: Receiver<Command>) {
        let mut timeline = Timeline {
            playing: false,
            next: 0,
            fed: Instant::now(),
        };
        let failure = loop {
            let command = match timeline.playing {
                true => match self.pace(&mut feed, &mut timeline) {
                    Ok(wait) => commands.recv_timeout(wait),
                    Err(err) => break Some(err),
                },
                false => commands.recv().map_err(|_| RecvTimeoutError::Disconnected),
            };
            match command {
                Ok(Command::Play) => {
                    if let Err(err) = self.play(&mut feed, &mut timeline) {
                        break Some(err);
                    }
                }
                Ok(Command::Pause(done)) => {
                    self.pause(&mut timeline);
                    let _ = done.send(());
                }
                Err(RecvTimeoutError::Timeout) => {}
                Ok(Command::Stop) | Err(RecvTimeoutError::Disconnected) => break None,
            }
        };
        self.pause(&mut timeline);
        // a pause waiting on this thread returns once the channel closes, so the error callback
        // may take whatever the pausing thread holds
        drop(commands);
        if let Some(err) = failure {
            emit_error(&feed.error_callback, err);
        }
    }

    /// Fills the queue up to its lead from where the stopped clock stands and starts it there.
    ///
    /// The clock keeps its time across a pause. AVFoundation applies a new clock time some time
    /// after it is set, so moving it would leave the feeding loop reading a time the clock has
    /// already left.
    fn play(&self, feed: &mut Feed, timeline: &mut Timeline) -> Result<(), Error> {
        if timeline.playing {
            return Ok(());
        }
        // a flush while paused found the queue already empty
        self.flushed.store(false, Ordering::Release);
        let start = self.now();
        let lead = feed.lead.load(Ordering::Relaxed);
        timeline.next = start;
        while timeline.next - start < lead {
            autoreleasepool(|_| self.enqueue(feed, timeline.next, start))?;
            timeline.next += feed.frames as i64;
        }
        unsafe { self.clock.setRate(1.0) };
        timeline.playing = true;
        timeline.fed = Instant::now();
        Ok(())
    }

    /// Stops the clock where it stands and drops what is queued, as stopping an AudioUnit drops
    /// what it holds, so the next play starts with fresh audio rather than the tail of what
    /// played before.
    fn pause(&self, timeline: &mut Timeline) {
        if timeline.playing {
            unsafe {
                self.clock.setRate(0.0);
                self.audio.flush();
            }
            timeline.playing = false;
        }
    }

    /// Starts the renderer over after it dropped its queue on its own, as a pause and a play would.
    ///
    /// A spatial audio mode change rebuilds the renderer's audio queue while the clock runs, and
    /// a queue rebuilt that way may stay silent while the clock goes on. Stopping the clock first
    /// makes the next start anchor the clock afresh, as the first play did.
    fn restart(&self, feed: &mut Feed, timeline: &mut Timeline) -> Result<(), Error> {
        self.pause(timeline);
        self.play(feed, timeline)
    }

    /// Tops the queue up to its lead and returns how long to wait before the next top-up.
    fn pace(&self, feed: &mut Feed, timeline: &mut Timeline) -> Result<Duration, Error> {
        if unsafe { self.audio.status() } == AVQueuedSampleBufferRenderingStatus::Failed {
            let reason = unsafe { self.audio.error() }
                .map(|err| err.localizedDescription().to_string())
                .unwrap_or_else(|| "unknown error".into());
            return Err(Error::with_message(
                ErrorKind::StreamInvalidated,
                format!("spatial renderer failed: {reason}"),
            ));
        }
        if self.flushed.swap(false, Ordering::AcqRel) {
            self.restart(feed, timeline)?;
        }
        let now = self.now();
        let mut lead = feed.lead.load(Ordering::Relaxed);
        if timeline.next < now {
            let _ = try_emit_error(&feed.error_callback, ErrorKind::Xrun.into());
            let longest = (LONGEST_LEAD.as_secs_f64() * feed.rate as f64) as i64;
            lead = (lead + lead / 2).min(longest);
            feed.lead.fetch_max(lead, Ordering::Relaxed);
            // A buffer that starts at the clock is already late, so leave one buffer of silence.
            timeline.next = now + feed.frames as i64;
        }
        while timeline.next - now < lead && unsafe { self.audio.isReadyForMoreMediaData() } {
            autoreleasepool(|_| self.enqueue(feed, timeline.next, now))?;
            timeline.next += feed.frames as i64;
            timeline.fed = Instant::now();
        }
        if timeline.fed.elapsed() > STALL {
            return Err(Error::with_message(
                ErrorKind::StreamInvalidated,
                "spatial renderer stopped taking audio",
            ));
        }
        let due = (timeline.next - now - lead + 1).clamp(0, feed.frames as i64);
        Ok(frames_to_duration(due as FrameCount, feed.rate).max(Duration::from_millis(1)))
    }

    /// Has the data callback fill one buffer that starts at presentation frame `first` and
    /// enqueues it. `now` is the clock's frame, which dates the buffer for the callback.
    fn enqueue(&self, feed: &mut Feed, first: i64, now: i64) -> Result<(), Error> {
        let samples = feed.frames * feed.channels;
        let bytes = samples * feed.sample_format.sample_size();
        let block = block_buffer(bytes)?;
        let mut data = null_mut();
        let status = unsafe { block.data_pointer(0, null_mut(), null_mut(), &mut data) };
        check(status, "cannot reach the audio block")?;
        // SAFETY: the block owns `bytes` contiguous bytes, allocated by CoreMedia's default
        // allocator and so aligned for every sample type.
        let buffer = unsafe { std::slice::from_raw_parts_mut(data.cast::<u8>(), bytes) };
        fill_equilibrium(buffer, feed.sample_format);
        let mut data = unsafe { Data::from_parts(data.cast(), samples, feed.sample_format) };

        let callback =
            host_time_to_stream_instant(unsafe { mach2::mach_time::mach_absolute_time() })?;
        let ahead = (first - now).max(0) as FrameCount;
        let timestamp = OutputStreamTimestamp {
            callback,
            playback: callback + frames_to_duration(ahead, feed.rate),
        };
        (feed.data_callback)(&mut data, &OutputCallbackInfo { timestamp });

        let packet = sample_buffer(&block, &self.format, feed.frames, first, self.rate)?;
        unsafe { self.audio.enqueueSampleBuffer(&packet) };
        Ok(())
    }

    /// The synchronizer's clock, in frames.
    fn now(&self) -> i64 {
        unsafe {
            self.clock
                .currentTime()
                .convert_scale(self.rate, CMTimeRoundingMethod::Default)
                .value
        }
    }
}

impl Drop for Renderer {
    fn drop(&mut self) {
        unsafe {
            let center = NSNotificationCenter::defaultCenter();
            for observer in &self.observers {
                center.removeObserver(observer.as_ref());
            }
            self.clock.setRate(0.0);
            self.audio.flush();
        }
    }
}

/// Raises the calling thread to the user-interactive quality of service, which macOS schedules
/// ahead of ordinary work, so the queue is topped up on time on a busy machine.
fn promote_thread() {
    const QOS_CLASS_USER_INTERACTIVE: u32 = 0x21;
    extern "C" {
        fn pthread_set_qos_class_self_np(qos_class: u32, relative_priority: i32) -> i32;
    }
    // SAFETY: the call only changes the scheduling class of the calling thread.
    unsafe { pthread_set_qos_class_self_np(QOS_CLASS_USER_INTERACTIVE, 0) };
}

/// The frames each call of the data callback fills: the requested size when it is fixed, which
/// must lie in the device's range as it must for an AudioUnit, otherwise the device's own.
fn buffer_frames(device: AudioDeviceID, size: BufferSize) -> Result<usize, Error> {
    match size {
        BufferSize::Fixed(frames) => {
            if let Ok(SupportedBufferSize::Range { min, max }) =
                get_io_buffer_frame_size_range(device)
            {
                if !(min..=max).contains(&frames) {
                    return Err(Error::with_message(
                        ErrorKind::UnsupportedConfig,
                        format!("Buffer size {frames} is not in the supported range {min}..={max}"),
                    ));
                }
            }
            Ok(frames as usize)
        }
        BufferSize::Default => Ok(device_u32(
            device,
            kAudioDevicePropertyBufferFrameSize,
            kAudioObjectPropertyScopeGlobal,
        )
        .filter(|&frames| frames > 0)
        .map_or(DEFAULT_FRAMES, |frames| frames as usize)),
    }
}

/// How many frames to keep queued ahead of the clock on `device`: everything the device holds
/// back before the speaker, two buffers of the stream and [`MARGIN`].
fn lead_frames(device: AudioDeviceID, frames: usize, rate: SampleRate) -> i64 {
    let held: u32 = [
        (kAudioDevicePropertyLatency, kAudioObjectPropertyScopeOutput),
        (
            kAudioDevicePropertySafetyOffset,
            kAudioObjectPropertyScopeOutput,
        ),
        (
            kAudioDevicePropertyBufferFrameSize,
            kAudioObjectPropertyScopeGlobal,
        ),
    ]
    .into_iter()
    .filter_map(|(selector, scope)| device_u32(device, selector, scope))
    .sum();
    let margin = (MARGIN.as_secs_f64() * rate as f64) as i64;
    i64::from(held) + 2 * frames as i64 + margin
}

/// Reads a `u32` property of `device`, or `None` when the device does not answer.
fn device_u32(
    device: AudioDeviceID,
    selector: AudioObjectPropertySelector,
    scope: AudioObjectPropertyScope,
) -> Option<u32> {
    let address = AudioObjectPropertyAddress {
        mSelector: selector,
        mScope: scope,
        mElement: kAudioObjectPropertyElementMain,
    };
    let mut value = 0u32;
    let mut size = mem::size_of::<u32>() as u32;
    // SAFETY: every selector passed here names a UInt32 property, and the status is checked
    // before the value is used.
    let status = unsafe {
        AudioObjectGetPropertyData(
            device,
            NonNull::from(&address),
            0,
            null(),
            NonNull::from(&mut size),
            NonNull::from(&mut value).cast(),
        )
    };
    (status == 0).then_some(value)
}

/// Describes the stream's interleaved PCM the way the AudioUnit path does.
fn format_description(
    config: StreamConfig,
    sample_format: SampleFormat,
) -> Result<CFRetained<CMFormatDescription>, Error> {
    let asbd = asbd_from_config(config, sample_format);
    let mut description = null();
    let status = unsafe {
        CMAudioFormatDescriptionCreate(
            None,
            NonNull::from(&asbd),
            0,
            null(),
            0,
            null(),
            None,
            NonNull::from(&mut description),
        )
    };
    if status != 0 {
        return Err(Error::with_message(
            ErrorKind::UnsupportedConfig,
            format!("AVFoundation cannot play {sample_format} audio ({status})"),
        ));
    }
    let description = NonNull::new(description.cast_mut()).ok_or_else(|| {
        Error::with_message(ErrorKind::BackendError, "missing audio format description")
    })?;
    // SAFETY: CMAudioFormatDescriptionCreate follows the create rule.
    Ok(unsafe { CFRetained::from_raw(description) })
}

/// A block of `bytes` bytes that CoreMedia allocates and owns.
fn block_buffer(bytes: usize) -> Result<CFRetained<CMBlockBuffer>, Error> {
    let mut block = null_mut();
    let status = unsafe {
        CMBlockBuffer::create_with_memory_block(
            None,
            null_mut(),
            bytes,
            None,
            null(),
            0,
            bytes,
            kCMBlockBufferAssureMemoryNowFlag,
            NonNull::from(&mut block),
        )
    };
    check(status, "cannot allocate an audio block")?;
    let block = NonNull::new(block)
        .ok_or_else(|| Error::with_message(ErrorKind::BackendError, "missing audio block"))?;
    // SAFETY: CMBlockBufferCreateWithMemoryBlock follows the create rule.
    Ok(unsafe { CFRetained::from_raw(block) })
}

/// Wraps `frames` frames in `block` as one sample buffer presented at frame `first`, timed in
/// frames so it never rounds to the clock's seconds.
fn sample_buffer(
    block: &CMBlockBuffer,
    format: &CMFormatDescription,
    frames: usize,
    first: i64,
    rate: i32,
) -> Result<CFRetained<CMSampleBuffer>, Error> {
    let mut buffer = null_mut();
    let status = unsafe {
        CMAudioSampleBufferCreateWithPacketDescriptions(
            None,
            Some(block),
            true,
            None,
            null_mut(),
            format,
            frames as isize,
            CMTime::new(first, rate),
            null(),
            NonNull::from(&mut buffer),
        )
    };
    check(status, "cannot package an audio block")?;
    let buffer = NonNull::new(buffer)
        .ok_or_else(|| Error::with_message(ErrorKind::BackendError, "missing sample buffer"))?;
    // SAFETY: CMAudioSampleBufferCreateWithPacketDescriptions follows the create rule.
    Ok(unsafe { CFRetained::from_raw(buffer) })
}

fn check(status: i32, what: &str) -> Result<(), Error> {
    match status {
        0 => Ok(()),
        status => Err(Error::with_message(
            ErrorKind::BackendError,
            format!("{what} ({status})"),
        )),
    }
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::AtomicUsize;

    use super::*;
    use crate::{
        traits::{DeviceTrait, HostTrait, StreamTrait},
        StreamInstant,
    };

    /// Plays a spatial stream on the default output and checks that AVFoundation pulls audio
    /// at the device's pace, with playback times that never move back, and stops pulling while
    /// paused.
    #[test]
    fn spatial_stream_pulls_audio_through_a_pause() {
        if !available() {
            eprintln!("spatial: skipped, AVFoundation cannot spatialize before macOS 12");
            return;
        }
        let host = crate::default_host();
        let Some(device) = host.default_output_device() else {
            eprintln!("spatial: skipped, no default output device");
            return;
        };
        let device = device.with_spatial_audio(true);
        let config = device.default_output_config().unwrap().config();
        let calls = Arc::new(AtomicUsize::new(0));
        let latest = Arc::new(Mutex::new(None::<StreamInstant>));
        let errors = Arc::new(Mutex::new(Vec::new()));
        let stream = {
            let (calls, latest, errors) = (calls.clone(), latest.clone(), errors.clone());
            device
                .build_output_stream(
                    config,
                    move |data: &mut [f32], info: &OutputCallbackInfo| {
                        data.fill(0.0);
                        let mut latest = latest.lock().unwrap();
                        assert!(latest.is_none_or(|last| info.timestamp().playback >= last));
                        *latest = Some(info.timestamp().playback);
                        calls.fetch_add(1, Ordering::Relaxed);
                    },
                    move |err| errors.lock().unwrap().push(err.kind()),
                    None,
                )
                .unwrap()
        };
        let frames = stream.buffer_size().unwrap() as f64;
        stream.play().unwrap();
        thread::sleep(Duration::from_secs(1));
        stream.pause().unwrap();
        let played = calls.load(Ordering::Relaxed);
        thread::sleep(Duration::from_millis(300));
        assert_eq!(calls.load(Ordering::Relaxed), played, "fed while paused");
        stream.play().unwrap();
        thread::sleep(Duration::from_secs(1));
        drop(stream);

        let seconds = calls.load(Ordering::Relaxed) as f64 * frames / config.sample_rate as f64;
        eprintln!(
            "spatial: fed {seconds:.2} s in 2 s of playing, {frames} frames a buffer, errors {:?}",
            errors.lock().unwrap()
        );
        assert!((1.5..3.5).contains(&seconds), "fed {seconds:.2} s in 2 s");
        let errors = errors.lock().unwrap();
        assert!(
            errors.iter().all(|kind| *kind == ErrorKind::Xrun),
            "{errors:?}"
        );
    }

    #[test]
    fn lead_covers_two_buffers_and_the_margin_without_device_properties() {
        // No device answers to id 0, so only the stream's own share remains.
        assert_eq!(lead_frames(0, 512, 48_000), 2 * 512 + 2_400);
    }
}
