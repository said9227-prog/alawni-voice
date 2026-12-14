package com.alawni.voice.speech

import com.alawni.voice.models.EngineType
import com.alawni.voice.models.ResolvedModelFiles
import com.alawni.voice.models.SupportedLanguage
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

/**
 * Production Sherpa-ONNX backend using CPU inference (safe and thermal-friendly for MediaTek MT6765
 * / PowerVR GE8320). Supports both true streaming Zipformer Transducer (OnlineRecognizer) and
 * low-latency VAD-chunked sequential streaming Whisper (OfflineRecognizer + Silero VAD).
 */
class SherpaRecognizerBackend : RecognizerBackend {

  private var onlineRecognizer: OnlineRecognizer? = null
  private var onlineStream: OnlineStream? = null

  private var offlineRecognizer: OfflineRecognizer? = null
  private var vad: Vad? = null

  // Pre-allocated rolling buffer for live partial Whisper inference (up to 16 seconds @ 16kHz)
  private val activeSpeechBuffer = FloatArray(16_000 * 16)
  private var activeSpeechSize = 0
  private var samplesSinceLastPartialDecode = 0
  private var vadWindowBuffer = FloatArray(512)
  private var vadWindowPos = 0

  private var committedStreamText = StringBuilder()

  override var isLoaded: Boolean = false
    private set
  override var activeModelId: String? = null
    private set
  override var activeLanguageCode: String? = null
    private set
  override var engineType: EngineType? = null
    private set

  @Synchronized
  override fun load(
    files: ResolvedModelFiles,
    language: SupportedLanguage,
    numThreads: Int,
  ) {
    release()
    val safeThreads = numThreads.coerceIn(1, 4)

    when (files.engineType) {
      EngineType.ZIPFORMER_ONLINE -> {
        val joinerPath = files.joinerPath
          ?: throw IllegalStateException("ملف joiner مفقود لنموذج البث المباشر")
        val config = OnlineRecognizerConfig(
          featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
          modelConfig = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
              encoder = files.encoderPath,
              decoder = files.decoderPath,
              joiner = joinerPath,
            ),
            tokens = files.tokensPath,
            numThreads = safeThreads,
            provider = "cpu",
            debug = false,
          ),
          endpointConfig = EndpointConfig(
            rule1 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 2.0f, minUtteranceLength = 0.0f),
            rule2 = EndpointRule(mustContainNonSilence = true, minTrailingSilence = 1.0f, minUtteranceLength = 0.0f),
            rule3 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 0.0f, minUtteranceLength = 20.0f),
          ),
        )
        val rec = OnlineRecognizer(assetManager = null, config = config)
        onlineRecognizer = rec
        onlineStream = rec.createStream()
      }

      EngineType.WHISPER_VAD -> {
        val vadModelPath = files.vadModelPath
          ?: throw IllegalStateException("نموذج Silero VAD غير متوفر")
        val vadConfig = VadModelConfig(
          sileroVadModelConfig = SileroVadModelConfig(
            model = vadModelPath,
            threshold = 0.45f,
            minSilenceDuration = 0.45f,
            minSpeechDuration = 0.25f,
            windowSize = VAD_WINDOW_SIZE,
            maxSpeechDuration = 14.0f,
          ),
          sampleRate = SAMPLE_RATE,
          numThreads = 1,
          provider = "cpu",
          debug = false,
        )
        vad = Vad(assetManager = null, config = vadConfig)

        val whisperConfig = OfflineRecognizerConfig(
          featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
          modelConfig = OfflineModelConfig(
            whisper = OfflineWhisperModelConfig(
              encoder = files.encoderPath,
              decoder = files.decoderPath,
              language = language.code,
              task = "transcribe",
              tailPaddings = 1000,
            ),
            tokens = files.tokensPath,
            numThreads = safeThreads,
            provider = "cpu",
            debug = false,
          ),
        )
        offlineRecognizer = OfflineRecognizer(assetManager = null, config = whisperConfig)
      }
    }

    activeSpeechSize = 0
    samplesSinceLastPartialDecode = 0
    vadWindowPos = 0
    committedStreamText.clear()

    activeModelId = files.modelId
    activeLanguageCode = language.code
    engineType = files.engineType
    isLoaded = true
  }

  /**
   * Feeds a PCM float chunk and returns live partial text or finalized text prefix if updated.
   * For [EngineType.WHISPER_VAD], returns partial text prefixed with [PARTIAL_PREFIX] while speaking,
   * or committed finalized segment prefixed with [FINAL_PREFIX] when VAD detects an utterance boundary.
   */
  @Synchronized
  override fun feedPcmChunk(samples: FloatArray, sampleRate: Int): String? {
    if (!isLoaded) return null
    return when (engineType) {
      EngineType.ZIPFORMER_ONLINE -> feedOnlineChunk(samples, sampleRate)
      EngineType.WHISPER_VAD -> feedWhisperVadChunk(samples)
      null -> null
    }
  }

  private fun feedOnlineChunk(samples: FloatArray, sampleRate: Int): String? {
    val rec = onlineRecognizer ?: return null
    val stream = onlineStream ?: return null
    stream.acceptWaveform(samples, sampleRate)
    while (rec.isReady(stream)) {
      rec.decode(stream)
    }
    val text = rec.getResult(stream).text.trim()
    if (rec.isEndpoint(stream)) {
      rec.reset(stream)
      return if (text.isNotEmpty()) "$FINAL_PREFIX$text" else null
    }
    return if (text.isNotEmpty()) "$PARTIAL_PREFIX$text" else null
  }

  private fun feedWhisperVadChunk(samples: FloatArray): String? {
    val vadEngine = vad ?: return null
    val offlineRec = offlineRecognizer ?: return null

    var offset = 0
    while (offset < samples.size) {
      val remainingInWindow = VAD_WINDOW_SIZE - vadWindowPos
      val toCopy = minOf(remainingInWindow, samples.size - offset)
      System.arraycopy(samples, offset, vadWindowBuffer, vadWindowPos, toCopy)
      vadWindowPos += toCopy
      offset += toCopy

      if (vadWindowPos == VAD_WINDOW_SIZE) {
        vadEngine.acceptWaveform(vadWindowBuffer)
        if (vadEngine.isSpeechDetected()) {
          appendToActiveBuffer(vadWindowBuffer, VAD_WINDOW_SIZE)
        }
        vadWindowPos = 0
      }
    }

    // Check if VAD produced a complete speech segment ready for final authoritative decode
    if (!vadEngine.empty()) {
      val combinedFinal = StringBuilder()
      while (!vadEngine.empty()) {
        val segment = vadEngine.front()
        vadEngine.pop()
        if (segment.samples.size >= MIN_FINAL_SAMPLES) {
          val decoded = decodeWhisper(offlineRec, segment.samples)
          if (decoded.isNotBlank()) {
            if (combinedFinal.isNotEmpty()) combinedFinal.append(' ')
            combinedFinal.append(decoded)
          }
        }
      }
      activeSpeechSize = 0
      samplesSinceLastPartialDecode = 0
      val finalStr = combinedFinal.toString().trim()
      if (finalStr.isNotEmpty()) {
        return "$FINAL_PREFIX$finalStr"
      }
    }

    // Low-latency sequential partial decoding while user is actively speaking (~every 1.1s)
    if (vadEngine.isSpeechDetected() &&
      activeSpeechSize >= MIN_PARTIAL_SAMPLES &&
      samplesSinceLastPartialDecode >= PARTIAL_DECODE_INTERVAL_SAMPLES
    ) {
      samplesSinceLastPartialDecode = 0
      val slice = activeSpeechBuffer.copyOf(activeSpeechSize)
      val partial = decodeWhisper(offlineRec, slice)
      if (partial.isNotBlank()) {
        return "$PARTIAL_PREFIX$partial"
      }
    }

    return null
  }

  @Synchronized
  override fun flushFinal(): String? {
    if (!isLoaded) return null
    return when (engineType) {
      EngineType.ZIPFORMER_ONLINE -> {
        val rec = onlineRecognizer ?: return null
        val stream = onlineStream ?: return null
        stream.inputFinished()
        while (rec.isReady(stream)) {
          rec.decode(stream)
        }
        val text = rec.getResult(stream).text.trim()
        rec.reset(stream)
        text.takeIf { it.isNotEmpty() }
      }

      EngineType.WHISPER_VAD -> {
        val vadEngine = vad ?: return null
        val offlineRec = offlineRecognizer ?: return null
        if (vadWindowPos > 0) {
          val padded = FloatArray(VAD_WINDOW_SIZE)
          System.arraycopy(vadWindowBuffer, 0, padded, 0, vadWindowPos)
          vadEngine.acceptWaveform(padded)
          vadWindowPos = 0
        }
        vadEngine.flush()

        val resultBuilder = StringBuilder()
        var decodedAnySegment = false
        while (!vadEngine.empty()) {
          val segment = vadEngine.front()
          vadEngine.pop()
          decodedAnySegment = true
          if (segment.samples.size >= MIN_PARTIAL_SAMPLES) {
            val text = decodeWhisper(offlineRec, segment.samples)
            if (text.isNotBlank()) {
              if (resultBuilder.isNotEmpty()) resultBuilder.append(' ')
              resultBuilder.append(text)
            }
          }
        }

        if (!decodedAnySegment && activeSpeechSize >= MIN_PARTIAL_SAMPLES) {
          val tailText = decodeWhisper(offlineRec, activeSpeechBuffer.copyOf(activeSpeechSize))
          if (tailText.isNotBlank()) {
            resultBuilder.append(tailText)
          }
        }

        activeSpeechSize = 0
        samplesSinceLastPartialDecode = 0
        vadEngine.clear()
        resultBuilder.toString().trim().takeIf { it.isNotEmpty() }
      }

      null -> null
    }
  }

  @Synchronized
  override fun resetSession() {
    activeSpeechSize = 0
    samplesSinceLastPartialDecode = 0
    vadWindowPos = 0
    committedStreamText.clear()
    vad?.clear()
    val rec = onlineRecognizer
    val stream = onlineStream
    if (rec != null && stream != null) {
      rec.reset(stream)
    }
  }

  @Synchronized
  override fun release() {
    isLoaded = false
    activeModelId = null
    activeLanguageCode = null
    engineType = null
    activeSpeechSize = 0
    samplesSinceLastPartialDecode = 0
    vadWindowPos = 0

    runCatching { onlineStream?.release() }
    onlineStream = null
    runCatching { onlineRecognizer?.release() }
    onlineRecognizer = null
    runCatching { vad?.release() }
    vad = null
    runCatching { offlineRecognizer?.release() }
    offlineRecognizer = null
  }

  private fun appendToActiveBuffer(frame: FloatArray, count: Int) {
    if (activeSpeechSize + count > activeSpeechBuffer.size) {
      // Shift buffer forward by 4 seconds to keep memory bounded without allocations
      val drop = minOf(activeSpeechSize, 16_000 * 4)
      val remaining = activeSpeechSize - drop
      System.arraycopy(activeSpeechBuffer, drop, activeSpeechBuffer, 0, remaining)
      activeSpeechSize = remaining
    }
    System.arraycopy(frame, 0, activeSpeechBuffer, activeSpeechSize, count)
    activeSpeechSize += count
    samplesSinceLastPartialDecode += count
  }

  private fun decodeWhisper(rec: OfflineRecognizer, samples: FloatArray): String {
    val stream = rec.createStream()
    return try {
      stream.acceptWaveform(samples, SAMPLE_RATE)
      rec.decode(stream)
      rec.getResult(stream).text.trim()
    } finally {
      stream.release()
    }
  }

  companion object {
    const val SAMPLE_RATE = 16_000
    const val VAD_WINDOW_SIZE = 512
    private const val MIN_PARTIAL_SAMPLES = 9_600 // 0.6s
    private const val MIN_FINAL_SAMPLES = 4_800 // 0.3s
    private const val PARTIAL_DECODE_INTERVAL_SAMPLES = 17_600 // ~1.1s

    const val PARTIAL_PREFIX = "__PARTIAL__:"
    const val FINAL_PREFIX = "__FINAL__:"
  }
}
