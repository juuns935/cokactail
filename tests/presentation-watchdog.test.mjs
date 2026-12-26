import test from 'node:test';
import assert from 'node:assert/strict';
import { createPresentationWatchdog } from '../web/presentation-watchdog.js';

/** Runs one check for each reading of the statistics, on a picture that does not change. */
async function run(t, readings) {
  t.mock.timers.enable({ apis: ['setInterval'] });
  const calls = [];
  const stream = {};
  const video = { paused: false, srcObject: stream, requestVideoFrameCallback: () => 1, cancelVideoFrameCallback() {} };
  let next = 0;
  const watchdog = createPresentationWatchdog({
    video,
    isSessionActive: () => true,
    getVisibilityState: () => 'visible',
    readDiag: async () => readings[next++],
    onRequestKeyframe: () => calls.push('keyframe'),
    onReconnect: () => calls.push('reconnect'),
    checkIntervalMs: 10,
  });
  watchdog.start();
  for (let i = 0; i < readings.length; i++) {
    t.mock.timers.tick(10);
    await new Promise((resolve) => setImmediate(resolve));
  }
  watchdog.stop();
  assert.equal(video.srcObject, stream, 'the last picture stays');
  return calls;
}

test('frames that arrive but are not decoded ask for a key frame, then for a new connection', async (t) => {
  assert.deepEqual(await run(t, [
    { framesReceived: 100, framesDecoded: 100 },
    { framesReceived: 200, framesDecoded: 100 },
    { framesReceived: 300, framesDecoded: 100 },
    { framesReceived: 400, framesDecoded: 100 },
  ]), ['keyframe', 'reconnect']);
});

test('a still desktop, of which few frames arrive, is left alone', async (t) => {
  assert.deepEqual(await run(t, [
    { framesReceived: 100, framesDecoded: 100 },
    { framesReceived: 100, framesDecoded: 100 },
    { framesReceived: 103, framesDecoded: 100 },
    { framesReceived: 103, framesDecoded: 103 },
  ]), []);
});
