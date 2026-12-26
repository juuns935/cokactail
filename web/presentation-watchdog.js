const DEFAULT_CHECK_INTERVAL_MS = 3000;
const DEFAULT_MIN_DECODED_DELTA = 10;
// A session that stops again takes 9 to 27 seconds to connect, show a picture and be found out.
const STALL_WINDOW_MS = 60000;
// As many as when the first picture does not come.
const MAX_STALL_RECONNECTS = 2;

/** Ends the reconnects on a device where the picture stops in one session after the other. */
export function createStallLimit(now = Date.now) {
  let stalls = [];
  return {
    reset() { stalls = []; },
    mayReconnect() {
      stalls = [...stalls.filter((at) => now() - at < STALL_WINDOW_MS), now()];
      return stalls.length <= MAX_STALL_RECONNECTS;
    },
  };
}

export function createPresentationWatchdog({
  video,
  isSessionActive,
  isSuppressed = () => false,
  readDiag,
  onResumeVideo,
  onRequestKeyframe,
  onReconnect,
  checkIntervalMs = DEFAULT_CHECK_INTERVAL_MS,
  minDecodedDelta = DEFAULT_MIN_DECODED_DELTA,
  getVisibilityState = () => (typeof document !== 'undefined' ? document.visibilityState : 'visible'),
  scheduleFrame = (cb) => (typeof requestAnimationFrame === 'function' ? requestAnimationFrame(cb) : setTimeout(cb, 16)),
  cancelFrame = (id) => (typeof cancelAnimationFrame === 'function' ? cancelAnimationFrame(id) : clearTimeout(id)),
}) {
  let running = false;
  let checking = false;
  let rebinding = false;
  let pendingRebindStream = null;
  let checkTimer = null;
  let rvfcHandle = null;
  let rebindRaf = null;
  let presentedFrames = 0;
  let prevReceived = 0;
  let prevDecoded = null;
  let prevPresented = null;
  let stage = 0;

  const hasRvfc = () => typeof video?.requestVideoFrameCallback === 'function';

  const cancelRvfc = () => {
    if (rvfcHandle !== null) {
      if (typeof video?.cancelVideoFrameCallback === 'function') {
        video.cancelVideoFrameCallback(rvfcHandle);
      }
      rvfcHandle = null;
    }
  };

  const scheduleRvfc = () => {
    if (!running || !hasRvfc() || rvfcHandle !== null || !isSessionActive()) return;
    rvfcHandle = video.requestVideoFrameCallback(onFrame);
  };

  const onFrame = () => {
    rvfcHandle = null;
    if (!running || !isSessionActive()) return;
    presentedFrames++;
    stage = 0;
    scheduleRvfc();
  };

  const restorePendingStream = () => {
    const stream = pendingRebindStream;
    pendingRebindStream = null;
    rebinding = false;
    if (rebindRaf !== null) {
      cancelFrame(rebindRaf);
      rebindRaf = null;
    }
    if (stream && running && isSessionActive() && !video.srcObject) {
      video.srcObject = stream;
    }
  };

  const reset = () => {
    restorePendingStream();
    prevDecoded = null;
    prevPresented = null;
    stage = 0;
  };

  const isEligible = () => (
    running &&
    isSessionActive() &&
    getVisibilityState() === 'visible' &&
    !video.paused &&
    Boolean(video.srcObject) &&
    !isSuppressed()
  );

  const check = async () => {
    if (!isEligible()) {
      if (!rebinding) reset();
      return;
    }
    if (checking) return;
    checking = true;
    try {
      const diag = await readDiag();
      if (!isEligible()) {
        if (!rebinding) reset();
        return;
      }
      if (!diag || typeof diag.framesDecoded !== 'number') return;
      const afterReceived = diag.framesReceived ?? 0;
      const deltaReceived = afterReceived - prevReceived;
      prevReceived = afterReceived;
      const afterDecoded = diag.framesDecoded;
      const afterPresented = presentedFrames;
      if (prevDecoded === null || prevPresented === null) {
        prevDecoded = afterDecoded;
        prevPresented = afterPresented;
        return;
      }
      const deltaDecoded = afterDecoded - prevDecoded;
      const deltaPresented = afterPresented - prevPresented;
      prevDecoded = afterDecoded;
      prevPresented = afterPresented;
      if (deltaPresented > 0) {
        stage = 0;
        return;
      }
      // Chromium reports no error when an HEVC decoder stops, and has no other one to go on with.
      // If a key frame does not help, only a new connection does.
      const decoderStopped = deltaDecoded === 0 && deltaReceived >= minDecodedDelta;
      if (decoderStopped && stage === 0) {
        stage = 1;
        onRequestKeyframe?.();
      } else if (decoderStopped || deltaDecoded >= minDecodedDelta) {
        if (stage === 0) {
          stage = 1;
          const activeStream = video.srcObject;
          pendingRebindStream = activeStream;
          rebinding = true;
          video.srcObject = null;
          cancelRvfc();
          rebindRaf = scheduleFrame(() => {
            rebindRaf = null;
            const stream = pendingRebindStream;
            pendingRebindStream = null;
            rebinding = false;
            if (!running || !isSessionActive()) return;
            if (stream && !video.srcObject) video.srcObject = stream;
            if (getVisibilityState() !== 'visible') return;
            scheduleRvfc();
            onResumeVideo?.();
          });
          onRequestKeyframe?.();
        } else if (stage === 1) {
          stage = 2;
          stop();
          onReconnect?.();
        }
      }
    } finally {
      checking = false;
    }
  };

  const start = () => {
    if (running || !hasRvfc()) return;
    running = true;
    rebinding = false;
    reset();
    scheduleRvfc();
    checkTimer = setInterval(check, checkIntervalMs);
  };

  const stop = () => {
    running = false;
    pendingRebindStream = null;
    rebinding = false;
    if (checkTimer !== null) {
      clearInterval(checkTimer);
      checkTimer = null;
    }
    if (rebindRaf !== null) {
      cancelFrame(rebindRaf);
      rebindRaf = null;
    }
    cancelRvfc();
    reset();
  };

  const onPause = () => {
    if (!rebinding) reset();
  };

  const onPlaying = () => {
    if (!running || !isSessionActive()) return;
    cancelRvfc();
    scheduleRvfc();
  };

  return {
    start,
    stop,
    reset,
    onPause,
    onPlaying,
  };
}
