package com.aeonos.portalha

import android.content.Context
import android.media.MediaCodecInfo
import android.util.Log
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.library.util.sources.audio.NoAudioSource
import com.pedro.library.util.sources.video.Camera2Source
import com.pedro.rtspserver.RtspServerStream

// Headless camera -> H.264 (+ optional AAC) -> RTSP server. RtspServerStream is
// the source-based (no preview view) variant, so it runs in our background
// service. It owns Camera 0 (and the mic when audio is on) while streaming, so
// it replaces the MJPEG path; motion detection can't run at the same time.
class RtspStreamer(private val context: Context, private val port: Int = 8554) : ConnectChecker {

    companion object { private const val TAG = "PortalHA" }

    private var stream: RtspServerStream? = null
    @Volatile var isStreaming = false
        private set
    // Fired when the stream is fatally dead while isStreaming is still true —
    // the server socket failed to bind (EADDRINUSE after a restart) or a client
    // asked for video the encoder never produced (camera refused/never opened).
    // BridgeService uses it to flag recovery; without it these states were
    // invisible and the stream stayed dead until an app restart.
    @Volatile var onStreamDead: ((String) -> Unit)? = null
    // Live mic tap when the stream carries audio (see MicTapSource); BridgeService
    // resolves this through the streamer on every SoundMonitor chunk, so stream
    // restarts re-tap automatically without rewiring.
    @Volatile var micTap: MicTapSource? = null
        private set
    // True once the RTSP server socket is actually open. isStreaming flips at
    // startStream(), but the library only binds the socket after the encoder's
    // first SPS/PPS (0.5-5.5s later) — a viewer connecting in that gap fails and
    // backs off ~30s. BridgeService publishes this as the "Camera Live" sensor.
    @Volatile var isLive = false
        private set
    @Volatile var onLiveChange: ((Boolean) -> Unit)? = null
    private var liveGen = 0

    private fun setLive(v: Boolean) {
        if (isLive == v) return
        isLive = v
        Log.i(TAG, "rtsp live=$v")
        runCatching { onLiveChange?.invoke(v) }
    }

    // RtspServer has no "server started" callback, so poll its private socket
    // (same reflective access as rearmServerWait; minify is off). Gives up after
    // 30s — past the 5s wait + two re-arms the stream is declared dead anyway.
    private fun watchForLive(s: RtspServerStream) {
        val gen = ++liveGen
        Thread({
            val deadline = System.currentTimeMillis() + 30_000
            while (isStreaming && gen == liveGen && System.currentTimeMillis() < deadline) {
                val open = runCatching {
                    val srv = RtspServerStream::class.java.getDeclaredField("rtspServer")
                        .apply { isAccessible = true }.get(s)
                    val sock = srv.javaClass.getDeclaredField("server")
                        .apply { isAccessible = true }.get(srv) as? java.net.ServerSocket
                    sock != null && sock.isBound && !sock.isClosed
                }.getOrDefault(false)
                if (open) { if (gen == liveGen && isStreaming) setLive(true); return@Thread }
                try { Thread.sleep(100) } catch (_: InterruptedException) { return@Thread }
            }
        }, "rtsp-live-watch").apply { isDaemon = true }.start()
    }
    // Manual base offset (deg, 0/90/180/270) from the ROTATE button. 0 = camera
    // native landscape. Corrects the base on top of the accelerometer auto value.
    @Volatile var rotationOffset = 0
    // Auto component (deg) from the accelerometer / physical orientation, set by
    // BridgeService's OrientationEventListener — keeps the stream upright as the
    // Portal is physically turned (the OS display rotation is locked).
    @Volatile var autoRotation = 0
    // Left-right mirror of the encoded stream. RootEncoder applies the flip AFTER the
    // rotation (SizeCalculator.updateMatrix: scale then rotate), so this mirrors the final
    // upright picture at every rotation. It's a per-frame draw flag, so it applies live —
    // no restart, clients stay connected.
    @Volatile var mirror = false
        set(v) {
            field = v
            runCatching { stream?.getGlInterface()?.setIsStreamHorizontalFlip(v) }
        }

    // Both Portal+ models ("aloha" 1st-gen, "cipher" 2nd-gen) have a front camera
    // whose usable cam (Camera 0) reports only 1280x720 + 4:3 sizes but whose true
    // FOV is ~SQUARE — so any 16:9 request comes out stretched. Encoding a square
    // surface makes the stream natively display 1:1 in every player with no aspect
    // override (verified on aloha via raw frames; cipher shares the exact camera
    // architecture). 480x480 keeps the native vertical resolution.
    private val squashedFrontCam = android.os.Build.DEVICE.lowercase() in setOf("aloha", "cipher")

    // Capture params from the last start(), reused by restart() on rotation change.
    private var baseWidth = 1280
    private var baseHeight = 720
    private var baseFps = 15
    private var baseBitrate = 2_000_000
    private var baseAudio = true

    fun url() = "rtsp://${BridgeService.localIp() ?: "0.0.0.0"}:$port/"

    private fun currentRotation(): Int = (((rotationOffset + autoRotation) % 360) + 360) % 360

    fun start(width: Int, height: Int, fps: Int, bitrate: Int, withAudio: Boolean): Boolean {
        if (isStreaming) return true
        baseWidth = width; baseHeight = height; baseFps = fps; baseBitrate = bitrate; baseAudio = withAudio
        return runCatching {
            // Portal cameras are all front-facing; RootEncoder defaults to BACK
            // (empty here), so build the source explicitly on FRONT.
            val video = Camera2Source(context)
            if (video.getCameraFacing() != CameraHelper.Facing.FRONT) video.switchCamera()
            // Neither source opens the mic — critical so the RTSP stream doesn't
            // hold the capture slot and starve/garble Portal calls or fight the
            // SoundMonitor. withAudio uses MicTapSource: a copy of SoundMonitor's
            // capture (16 kHz mono, matching prepareAudio below), silence-filled
            // while the mic is yielded. Without audio, prepareAudio() is still
            // called to satisfy startStream() — an empty AAC track in the SDP.
            val audio = if (withAudio) MicTapSource().also { micTap = it }
                        else NoAudioSource()
            val s = RtspServerStream(context, port, this, video, audio)
            // Kill the library's per-packet logging ("BaseRtpSocket: wrote packet…",
            // ~150 lines/s with a UDP client like go2rtc attached) — it floods the
            // device log so hard that chatty prunes OUR diagnostics away.
            s.getStreamClient().setLogs(false)
            stream = s
            // Pass the LANDSCAPE capture dims + rotation; prepareVideo swaps the
            // ENCODER size itself for 90/270 (don't pre-swap — that double-swaps).
            // NOTE: portrait still letterboxes because the Portal front cam can only
            // capture landscape; the camera-fill is a library limitation. Fine for
            // a landscape-mounted Portal (auto-rotate keeps it landscape = no bars).
            val rot = currentRotation()
            // The squashing front cam scales its true FOV into whatever surface we ask
            // for. The two Portal+ models differ:
            //   aloha  - ~SQUARE FOV: encode 480x480 -> displays 1:1 natively, correct
            //            in any player with no override.
            //   cipher - 4:3 FOV but the cam is portrait-mounted, so making it upright
            //            (rot=90) forces the content into a 480x640 portrait buffer
            //            (the 4:3 scene squashed into 3:4). The stream is correct only
            //            when displayed at 4:3. RootEncoder can't bake that (no SAR
            //            setter; its scale modes only letterbox) so the 4:3 is applied
            //            viewer-side: HA WebRTC card adds a SAR via go2rtc's ffmpeg
            //            (#raw=-bsf:v h264_metadata=sample_aspect_ratio=16/9); VLC uses
            //            its 4:3 setting. TODO: a DIY encoder pipeline could stamp SAR.
            val corrected = squashedFrontCam && width * 9 == height * 16
            val isCipher = android.os.Build.DEVICE.equals("cipher", true)
            val encW = if (corrected) (if (isCipher) 640 else 480) else width
            val encH = if (corrected) 480 else height
            // Force H.264 Constrained Baseline — WebRTC browser decoders (and most
            // RTSP camera clients) need it. RootEncoder's default is HIGH profile,
            // which WebRTC rejects → "one keyframe then freeze". Fall back to the
            // encoder default if this device can't do Constrained Baseline.
            val profile = MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline
            val level = MediaCodecInfo.CodecProfileLevel.AVCLevel31
            var videoOk = s.prepareVideo(encW, encH, bitrate, fps, 2, rot, profile, level)
            if (!videoOk) {
                Log.w(TAG, "Constrained-Baseline prepare failed; using encoder default profile")
                videoOk = s.prepareVideo(encW, encH, bitrate, fps, 2, rot)
            }
            // Always prepare the audio encoder — startStream() requires it even with
            // NoAudioSource (NoAudioSource just means no mic is opened, no data fed).
            val audioOk = s.prepareAudio(16000, false, 64_000)
            if (videoOk && audioOk) {
                s.getGlInterface().setIsStreamHorizontalFlip(mirror)
                serverWaitRetries = 0
                s.startStream()
                isStreaming = true
                watchForLive(s)
                Log.i(TAG, "RTSP streaming on ${url()} ${encW}x${encH} rot=$rot mirror=$mirror squash=$squashedFrontCam (audio=$withAudio)")
                true
            } else {
                Log.w(TAG, "RTSP prepare failed (video=$videoOk audio=$audioOk)")
                runCatching { s.stopStream() }
                stream = null
                false
            }
        }.getOrElse { Log.w(TAG, "RTSP start error: ${it.message}", it); stream = null; false }
    }

    // Apply a new rotation by tearing the stream down and starting fresh with the
    // current rotation in prepareVideo. stopStream() interrupts RtspServer's accept
    // thread (the library leaks an uncaught InterruptedException — BridgeService's
    // crash guard swallows it); the settle delay lets that thread die and port 8554
    // release before the new server binds. Clients reconnect (resolution changes),
    // so only call on an actual orientation change, not continuously.
    fun restart(): Boolean {
        stop()
        // 350ms sometimes lost the race — the old accept thread hadn't released
        // port 8554 yet and the new bind died with EADDRINUSE (which also leaks
        // the port in-process). 700ms + the BridgeService dead-stream backoff
        // retries cover the tail.
        runCatching { Thread.sleep(700) }   // let the accept thread die + port release
        return start(baseWidth, baseHeight, baseFps, baseBitrate, baseAudio)
    }

    fun stop() {
        isStreaming = false
        liveGen++
        setLive(false)
        micTap = null
        runCatching { stream?.stopStream() }
        stream = null
        Log.i(TAG, "RTSP streaming stopped")
    }

    override fun onConnectionStarted(url: String) { Log.i(TAG, "rtsp client connecting: $url") }
    override fun onConnectionSuccess() { Log.i(TAG, "rtsp client connected") }
    // RtspServer.startServer() gives the encoder a HARD-CODED 5s to emit its first
    // SPS/PPS, then fails "video info is null" and never opens the socket. Under memory
    // pressure (the office omni also rendering 3 camera feeds) the OMX encoder's first
    // frame lands at ~5.5s, so every full restart died half a second short — forever.
    // The encoder is still running at that point, so just re-arm the server wait
    // (startServer() keeps the encoder's video info) instead of tearing it all down.
    // Minify is off, so the reflective field lookup is stable.
    private var serverWaitRetries = 0
    private fun rearmServerWait(): Boolean {
        val s = stream ?: return false
        if (serverWaitRetries >= 2) return false
        serverWaitRetries++
        return runCatching {
            val f = RtspServerStream::class.java.getDeclaredField("rtspServer").apply { isAccessible = true }
            val server = f.get(s)
            server.javaClass.getMethod("startServer").invoke(server)
            Log.i(TAG, "rtsp: encoder slow to first frame — re-armed server wait #$serverWaitRetries")
            true
        }.getOrElse { Log.w(TAG, "rtsp: re-arm failed: ${it.message}"); false }
    }

    override fun onConnectionFailed(reason: String) {
        Log.w(TAG, "rtsp failed: $reason")
        if (isStreaming && reason.contains("video info is null") && rearmServerWait()) return
        // Only the two known-fatal signatures kill the stream; per-client
        // handshake noise must not trigger restarts of a healthy stream.
        if (isStreaming &&
            (reason.contains("Server creation failed") || reason.contains("video info is null"))) {
            onStreamDead?.invoke(reason)
        }
    }
    override fun onNewBitrate(bitrate: Long) { }
    override fun onDisconnect() { Log.i(TAG, "rtsp client disconnected") }
    override fun onAuthError() { Log.w(TAG, "rtsp auth error") }
    override fun onAuthSuccess() { Log.i(TAG, "rtsp auth success") }
}
