package io.github.topiautio.blemeshctl.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.audio.AudioLightMapper
import io.github.topiautio.blemeshctl.audio.AudioMode
import io.github.topiautio.blemeshctl.audio.AudioReactiveEngine
import io.github.topiautio.blemeshctl.control.ControlState
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.QuickCommand
import io.github.topiautio.blemeshctl.control.SharedPreferencesControlStore
import io.github.topiautio.blemeshctl.library.LightNames
import io.github.topiautio.blemeshctl.protocol.TelinkProtocol
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Live audio-reactive colour streaming for a single light or group.
 *
 * Audio PCM samples are analysed exclusively in memory inside a background coroutine and discarded
 * immediately; nothing is stored or transmitted off the device. Capturing stops automatically when
 * leaving this screen so Bluetooth links and the microphone are released cleanly.
 */
class AudioReactiveActivity : BaseActivity() {
    private lateinit var target: ControlTarget
    private lateinit var targetText: TextView
    private lateinit var modeGroup: RadioGroup
    private lateinit var intervalLabel: TextView
    private lateinit var intervalSeek: SeekBar
    private lateinit var swatchView: View
    private lateinit var statsText: TextView
    private lateinit var levelBar: ProgressBar
    private lateinit var startStopButton: Button

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var captureJob: Job? = null
    private var commandChannel: Channel<QuickCommand.Colour>? = null
    private var activeMapper: AudioLightMapper? = null
    private var streaming = false
    private var streamSawBusy = false
    private var lastLatencyMillis: Long? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        target = targetFrom(intent) ?: run {
            finish()
            return
        }
        setContentView(R.layout.activity_audio)
        targetText = findViewById(R.id.audioTargetText)
        modeGroup = findViewById(R.id.audioModeGroup)
        intervalLabel = findViewById(R.id.audioIntervalLabel)
        intervalSeek = findViewById(R.id.audioIntervalSeek)
        swatchView = findViewById(R.id.audioColorSwatch)
        statsText = findViewById(R.id.audioStatsText)
        levelBar = findViewById(R.id.audioLevelBar)
        startStopButton = findViewById(R.id.audioStartStopButton)

        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        updateIntervalLabel()
        intervalSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                updateIntervalLabel()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
        startStopButton.setOnClickListener {
            if (streaming) stopStreaming(stopController = true) else beginStartFlow()
        }
    }

    override fun onStop() {
        stopStreaming(stopController = true)
        super.onStop()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    override fun render(state: ControlState) {
        super.render(state)
        targetText.text = controller.displayName(target)
        if (streaming) {
            if (state.busy) {
                streamSawBusy = true
            } else if (streamSawBusy) {
                // Controller program stopped from the activity bar or due to an error.
                stopStreaming(stopController = false)
            }
        }
        updateControls()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_RECORD_AUDIO) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startStreaming()
        } else {
            controller.postStatus(getString(R.string.audio_permission_denied))
        }
    }

    private fun beginStartFlow() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startStreaming()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.audio_privacy_dialog_title)
            .setMessage(R.string.audio_privacy_notice)
            .setPositiveButton(R.string.audio_privacy_confirm) { _, _ ->
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_RECORD_AUDIO)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun startStreaming() {
        if (streaming) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            controller.postStatus(getString(R.string.audio_permission_denied))
            return
        }
        val baseRgb = runCatching { TelinkProtocol.parseRgb(controller.settings.colour) }
            .getOrElse { TelinkProtocol.parseRgb(SharedPreferencesControlStore.DEFAULT_COLOUR) }
        val mode = selectedMode()
        val minIntervalSec = intervalSeek.progress.coerceIn(80, 500) / 1000.0
        val mapper = AudioLightMapper(
            mode = mode,
            baseColor = baseRgb,
            minIntervalSeconds = minIntervalSec,
        )

        val channel = Channel<QuickCommand.Colour>(Channel.CONFLATED)
        val accepted = controller.startLiveColorStream(
            target = target,
            title = getString(R.string.audio_title),
            commands = channel,
            onSent = { latencyMs ->
                mapper.recordSend(latencyMs.toDouble())
                lastLatencyMillis = latencyMs
                renderStats(mapper)
            },
            onError = {
                stopStreaming(stopController = false)
            },
        )
        if (!accepted) {
            channel.close()
            return
        }

        val minBufBytes = AudioRecord.getMinBufferSize(
            AudioReactiveEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufBytes <= 0) {
            channel.close()
            controller.stopProgram()
            controller.postStatus(getString(R.string.audio_mic_unavailable))
            return
        }
        val frameBytes = AudioReactiveEngine.FRAME_SAMPLES * 2
        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            AudioReactiveEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minBufBytes, frameBytes * 2),
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            channel.close()
            controller.stopProgram()
            controller.postStatus(getString(R.string.audio_mic_unavailable))
            return
        }

        activeMapper = mapper
        commandChannel = channel
        streaming = true
        streamSawBusy = false
        lastLatencyMillis = null
        updateControls()
        renderStats(mapper)

        val startNanos = System.nanoTime()
        captureJob = uiScope.launch(Dispatchers.Default) {
            val buffer = ShortArray(AudioReactiveEngine.FRAME_SAMPLES)
            try {
                record.startRecording()
                while (isActive) {
                    val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (read <= 0) continue
                    val slice = if (read == buffer.size) buffer else buffer.copyOf(read)
                    val frame = AudioReactiveEngine.analyzePcm16(slice, AudioReactiveEngine.SAMPLE_RATE)
                    val nowSec = (System.nanoTime() - startNanos) / 1_000_000_000.0
                    val command = mapper.feed(frame, nowSec)
                    val levelPct = min(100, (frame.rms * 300.0).toInt())
                    uiScope.launch {
                        if (!streaming) return@launch
                        levelBar.progress = levelPct
                        if (command != null) {
                            updateSwatch(Color.rgb(command.red, command.green, command.blue))
                        }
                        renderStats(mapper)
                    }
                    if (command != null) {
                        channel.trySend(QuickCommand.Colour(command.red, command.green, command.blue, command.brightness))
                    }
                }
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
            }
        }
    }

    private fun stopStreaming(stopController: Boolean) {
        val wasStreaming = streaming
        streaming = false
        streamSawBusy = false
        captureJob?.cancel()
        captureJob = null
        commandChannel?.close()
        commandChannel = null
        if (wasStreaming && stopController) {
            controller.stopProgram()
        }
        levelBar.progress = 0
        if (activeMapper == null) {
            statsText.setText(R.string.audio_stats_idle)
        }
        updateControls()
    }

    private fun selectedMode(): AudioMode = when (modeGroup.checkedRadioButtonId) {
        R.id.audioModeDrift -> AudioMode.DRIFT
        R.id.audioModePulse -> AudioMode.PULSE
        else -> AudioMode.BANDS
    }

    private fun updateIntervalLabel() {
        val ms = intervalSeek.progress.coerceIn(80, 500)
        intervalLabel.text = getString(R.string.audio_interval_label, ms)
    }

    private fun renderStats(mapper: AudioLightMapper) {
        val stats = mapper.stats()
        val latencyLabel = lastLatencyMillis?.let { getString(R.string.audio_latency_ms, it.toInt()) }
            ?: getString(R.string.audio_latency_pending)
        statsText.text = getString(
            R.string.audio_stats_running,
            stats.effectiveHz,
            latencyLabel,
            stats.commandsSent,
        )
    }

    private fun updateSwatch(colorInt: Int) {
        val density = resources.displayMetrics.density
        swatchView.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 8f * density
            setColor(colorInt)
        }
    }

    private fun updateControls() {
        val locked = streaming || controller.state.busy
        for (index in 0 until modeGroup.childCount) {
            modeGroup.getChildAt(index).isEnabled = !locked
        }
        intervalSeek.isEnabled = !locked
        if (streaming) {
            startStopButton.setText(R.string.audio_stop)
            startStopButton.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_stop, 0, 0, 0)
            startStopButton.isEnabled = true
        } else {
            startStopButton.setText(R.string.audio_start)
            startStopButton.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_play, 0, 0, 0)
            startStopButton.isEnabled = !controller.state.busy
        }
    }

    companion object {
        private const val REQUEST_RECORD_AUDIO = 201
        private const val EXTRA_LIGHT = "io.github.topiautio.blemeshctl.extra.LIGHT"
        private const val EXTRA_GROUP = "io.github.topiautio.blemeshctl.extra.GROUP"

        fun intent(context: Context, target: ControlTarget): Intent =
            Intent(context, AudioReactiveActivity::class.java).apply {
                when (target) {
                    is ControlTarget.Light -> putExtra(EXTRA_LIGHT, target.address)
                    is ControlTarget.Group -> putExtra(EXTRA_GROUP, target.name)
                }
            }

        private fun targetFrom(intent: Intent): ControlTarget? {
            intent.getStringExtra(EXTRA_LIGHT)?.takeIf(LightNames::isAddress)?.let {
                return ControlTarget.Light(it.uppercase(Locale.ROOT))
            }
            return intent.getStringExtra(EXTRA_GROUP)?.let { ControlTarget.Group(it) }
        }
    }
}
