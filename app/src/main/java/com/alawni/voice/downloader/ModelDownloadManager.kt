package com.alawni.voice.downloader

import com.alawni.voice.models.InstalledModelManifest
import com.alawni.voice.models.ModelCatalogRepository
import com.alawni.voice.models.ModelDownloadState
import com.alawni.voice.models.SpeechModelSpec
import com.alawni.voice.models.VadDependencySpec
import com.alawni.voice.utils.CryptoUtils
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

class ModelDownloadManager(
  private val catalogRepository: ModelCatalogRepository,
  private val httpClient: OkHttpClient = defaultHttpClient(),
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
  private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
  private val activeJobs = ConcurrentHashMap<String, Job>()
  private val pausedIds = ConcurrentHashMap.newKeySet<String>()

  private val _states = MutableStateFlow<Map<String, ModelDownloadState>>(emptyMap())
  val states: StateFlow<Map<String, ModelDownloadState>> = _states.asStateFlow()

  init {
    refreshAllStates()
  }

  fun refreshAllStates() {
    val catalog = catalogRepository.loadCatalog()
    val updated = LinkedHashMap<String, ModelDownloadState>()
    for (spec in catalog.models) {
      val current = _states.value[spec.id]
      if (current is ModelDownloadState.Downloading || current is ModelDownloadState.Verifying) {
        updated[spec.id] = current
        continue
      }
      updated[spec.id] = computeDiskState(spec, catalog.vadDependency)
    }
    _states.value = updated
  }

  private fun computeDiskState(
    spec: SpeechModelSpec,
    vadSpec: VadDependencySpec,
  ): ModelDownloadState {
    val verification = catalogRepository.resolveAndVerifyModel(
      spec = spec,
      vadSpec = vadSpec,
      verifyChecksums = false,
    )
    if (verification.isSuccess) {
      val manifest = catalogRepository.loadManifest(spec.id)
      return ModelDownloadState.Installed(
        verifiedSha256 = manifest?.archiveSha256.orEmpty(),
        totalSizeOnDiskBytes = catalogRepository.calculateInstallDiskSize(spec.id),
      )
    }
    val partFile = getPartFile(spec.id)
    if (partFile.exists() && partFile.length() > 0L) {
      return ModelDownloadState.Paused(
        downloadedBytes = partFile.length(),
        totalBytes = spec.downloadSizeBytes,
      )
    }
    return ModelDownloadState.NotInstalled
  }

  fun startOrResumeDownload(modelId: String) {
    val catalog = catalogRepository.loadCatalog()
    val spec = catalog.models.firstOrNull { it.id == modelId } ?: return
    if (activeJobs[modelId]?.isActive == true) return

    pausedIds.remove(modelId)
    val job = scope.launch {
      downloadInternal(spec, catalog.vadDependency)
    }
    activeJobs[modelId] = job
  }

  fun pauseDownload(modelId: String) {
    pausedIds.add(modelId)
    activeJobs.remove(modelId)?.cancel()
    val spec = catalogRepository.getModelById(modelId)
    val partFile = getPartFile(modelId)
    val downloaded = if (partFile.exists()) partFile.length() else 0L
    val total = spec?.downloadSizeBytes ?: 0L
    updateState(modelId, ModelDownloadState.Paused(downloaded, total))
  }

  fun deleteModel(modelId: String) {
    pausedIds.remove(modelId)
    activeJobs.remove(modelId)?.cancel()
    catalogRepository.deleteModel(modelId)
    updateState(modelId, ModelDownloadState.NotInstalled)
  }

  fun redownloadModel(modelId: String) {
    deleteModel(modelId)
    startOrResumeDownload(modelId)
  }

  /**
   * Synchronous/suspend entry point used both by UI coroutines and deterministic unit tests.
   */
  suspend fun downloadAndVerifyBlocking(
    spec: SpeechModelSpec,
    vadSpec: VadDependencySpec,
    maxRetries: Int = 3,
  ): Result<Unit> = withContext(ioDispatcher) {
    try {
      downloadInternal(spec, vadSpec, maxRetries)
      val finalState = _states.value[spec.id]
      if (finalState is ModelDownloadState.Installed) {
        Result.success(Unit)
      } else {
        val reason = (finalState as? ModelDownloadState.Failed)?.reasonAr ?: "فشل تنزيل الحزمة"
        Result.failure(IllegalStateException(reason))
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Result.failure(e)
    }
  }

  private suspend fun downloadInternal(
    spec: SpeechModelSpec,
    vadSpec: VadDependencySpec,
    maxRetries: Int = 3,
  ) {
    try {
      // Step 1: Ensure VAD dependency is downloaded if Whisper requires it
      if (spec.requiresVad) {
        val vadFile = catalogRepository.getVadFile(vadSpec)
        if (!vadFile.exists() || vadFile.length() < 100_000L) {
          updateState(
            spec.id,
            ModelDownloadState.Downloading(
              downloadedBytes = 0L,
              totalBytes = spec.downloadSizeBytes,
              bytesPerSecond = 0L,
              etaSeconds = null,
              statusTextAr = "جاري تنزيل كاشف الصوت Silero VAD...",
            ),
          )
          downloadSingleFileWithRetry(
            modelId = spec.id,
            url = vadSpec.downloadUrl,
            targetFile = vadFile,
            expectedTotalBytes = vadSpec.sizeBytes,
            expectedSha256 = vadSpec.expectedSha256,
            maxRetries = maxRetries,
            isAuxiliary = true,
            mainTotalBytes = spec.downloadSizeBytes,
          )
        }
      }

      // Step 2: Resumable download of the model archive (.tar.bz2)
      val partFile = getPartFile(spec.id)
      val serverShaHeader = downloadSingleFileWithRetry(
        modelId = spec.id,
        url = spec.downloadUrl,
        targetFile = partFile,
        expectedTotalBytes = spec.downloadSizeBytes,
        expectedSha256 = spec.expectedSha256,
        maxRetries = maxRetries,
        isAuxiliary = false,
        mainTotalBytes = spec.downloadSizeBytes,
      )

      // Step 3: Verify SHA-256 of downloaded archive
      updateState(spec.id, ModelDownloadState.Verifying("جاري التحقق من بصمة SHA-256..."))
      val archiveSha256 = CryptoUtils.sha256(partFile)
      val expectedArchiveSha = spec.expectedSha256?.takeIf { it.isNotBlank() }
        ?: serverShaHeader?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } }
      if (expectedArchiveSha != null && !archiveSha256.equals(expectedArchiveSha, ignoreCase = true)) {
        partFile.delete()
        updateState(
          spec.id,
          ModelDownloadState.Failed(
            reasonAr = "فشل التحقق من SHA-256: الملف تالف أو غير متطابق.",
            canResume = false,
          ),
        )
        return
      }

      // Step 4: Extract .tar.bz2 atomically into staging dir and verify all required files
      updateState(spec.id, ModelDownloadState.Verifying("جاري فك ضغط ملفات النموذج..."))
      val stagingDir = File(catalogRepository.getDownloadsTempDir(), "${spec.id}_staging")
      if (stagingDir.exists()) stagingDir.deleteRecursively()
      stagingDir.mkdirs()

      TarBz2Extractor.extract(partFile, stagingDir)

      val installDir = catalogRepository.getModelInstallDir(spec.id)
      if (installDir.exists()) installDir.deleteRecursively()
      if (!stagingDir.renameTo(installDir)) {
        stagingDir.copyRecursively(installDir, overwrite = true)
        stagingDir.deleteRecursively()
      }

      updateState(spec.id, ModelDownloadState.Verifying("جاري فحص اكتمال ملفات ONNX..."))
      val fileChecksums = LinkedHashMap<String, String>()
      val fileSizes = LinkedHashMap<String, Long>()
      installDir.walkTopDown().filter { it.isFile }.forEach { file ->
        val rel = file.relativeTo(installDir).path.replace('\\', '/')
        fileSizes[rel] = file.length()
        if (file.name.endsWith(".onnx") || file.name.endsWith("tokens.txt")) {
          fileChecksums[rel] = CryptoUtils.sha256(file)
        }
      }

      val manifest = InstalledModelManifest(
        modelId = spec.id,
        archiveSha256 = archiveSha256,
        fileChecksums = fileChecksums,
        fileSizes = fileSizes,
        installedAtMillis = System.currentTimeMillis(),
      )
      catalogRepository.saveManifest(manifest)

      val verifyResult = catalogRepository.resolveAndVerifyModel(
        spec = spec,
        vadSpec = vadSpec,
        verifyChecksums = true,
      )
      if (verifyResult.isFailure) {
        catalogRepository.deleteModel(spec.id)
        updateState(
          spec.id,
          ModelDownloadState.Failed(
            reasonAr = verifyResult.exceptionOrNull()?.message ?: "ملفات النموذج غير مكتملة",
            canResume = false,
          ),
        )
        return
      }

      // Remove archive after successful verification to save device storage
      partFile.delete()
      val totalDisk = catalogRepository.calculateInstallDiskSize(spec.id)
      updateState(
        spec.id,
        ModelDownloadState.Installed(
          verifiedSha256 = archiveSha256,
          totalSizeOnDiskBytes = totalDisk,
        ),
      )
    } catch (e: CancellationException) {
      if (pausedIds.contains(spec.id)) {
        val partFile = getPartFile(spec.id)
        updateState(
          spec.id,
          ModelDownloadState.Paused(
            downloadedBytes = if (partFile.exists()) partFile.length() else 0L,
            totalBytes = spec.downloadSizeBytes,
          ),
        )
      }
      throw e
    } catch (e: Exception) {
      val partFile = getPartFile(spec.id)
      val canResume = partFile.exists() && partFile.length() > 0L
      updateState(
        spec.id,
        ModelDownloadState.Failed(
          reasonAr = e.message ?: "تعذر إكمال التنزيل، تحقق من الاتصال.",
          canResume = canResume,
        ),
      )
    } finally {
      activeJobs.remove(spec.id)
    }
  }

  private suspend fun downloadSingleFileWithRetry(
    modelId: String,
    url: String,
    targetFile: File,
    expectedTotalBytes: Long,
    expectedSha256: String?,
    maxRetries: Int,
    isAuxiliary: Boolean,
    mainTotalBytes: Long,
  ): String? {
    var attempt = 0
    var lastError: Exception? = null
    while (attempt <= maxRetries) {
      try {
        return performHttpDownload(
          modelId = modelId,
          url = url,
          targetFile = targetFile,
          fallbackTotalBytes = expectedTotalBytes,
          isAuxiliary = isAuxiliary,
          mainTotalBytes = mainTotalBytes,
        ).also { serverSha ->
          if (!expectedSha256.isNullOrBlank()) {
            val actual = CryptoUtils.sha256(targetFile)
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
              targetFile.delete()
              throw IllegalStateException("فشل التحقق من SHA-256 للملف ${targetFile.name}")
            }
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        lastError = e
        attempt++
        if (attempt <= maxRetries && !pausedIds.contains(modelId)) {
          val backoffMs = (1000L shl (attempt - 1)).coerceAtMost(8000L)
          updateState(
            modelId,
            ModelDownloadState.Downloading(
              downloadedBytes = if (!isAuxiliary && targetFile.exists()) targetFile.length() else 0L,
              totalBytes = mainTotalBytes,
              bytesPerSecond = 0L,
              etaSeconds = null,
              statusTextAr = "انقطع الاتصال، إعادة المحاولة ($attempt/$maxRetries)...",
            ),
          )
          delay(backoffMs)
        } else {
          break
        }
      }
    }
    throw lastError ?: IOException("فشل التنزيل بعد عدة محاولات")
  }

  private fun performHttpDownload(
    modelId: String,
    url: String,
    targetFile: File,
    fallbackTotalBytes: Long,
    isAuxiliary: Boolean,
    mainTotalBytes: Long,
  ): String? {
    if (!url.startsWith("https://", ignoreCase = true) &&
      !url.startsWith("http://127.0.0.1") &&
      !url.startsWith("http://localhost")
    ) {
      throw SecurityException("يجب أن يكون رابط التنزيل عبر HTTPS فقط")
    }
    targetFile.parentFile?.mkdirs()
    val existingBytes = if (targetFile.exists()) targetFile.length() else 0L

    val requestBuilder = Request.Builder()
      .url(url)
      .header("User-Agent", "AlawniVoice-Android/1.0")
    if (existingBytes > 0L) {
      requestBuilder.header("Range", "bytes=$existingBytes-")
    }

    httpClient.newCall(requestBuilder.build()).execute().use { response ->
      if (response.code == 416 && existingBytes > 0L) {
        // Already downloaded completely
        return extractShaHeader(response.header("ETag"), response.header("X-Linked-ETag"))
      }

      if (!response.isSuccessful && response.code != 206) {
        throw IOException("خطأ من الخادم: HTTP ${response.code}")
      }

      val isPartial = response.code == 206
      val append = isPartial && existingBytes > 0L
      val startingOffset = if (append) existingBytes else 0L
      val body = response.body ?: throw IOException("استجابة فارغة من الخادم")
      val contentLen = body.contentLength()
      val totalBytes = when {
        isPartial && contentLen > 0L -> startingOffset + contentLen
        contentLen > 0L -> contentLen
        else -> fallbackTotalBytes
      }

      val serverSha = extractShaHeader(response.header("ETag"), response.header("X-Linked-ETag"))

      FileOutputStream(targetFile, append).use { out ->
        body.byteStream().use { input ->
          val buffer = ByteArray(32 * 1024)
          var downloaded = startingOffset
          val startTimeNs = System.nanoTime()
          var lastEmitNs = startTimeNs
          var bytesSinceLastEmit = 0L

          while (true) {
            if (pausedIds.contains(modelId)) {
              throw CancellationException("Paused by user")
            }
            val read = input.read(buffer)
            if (read == -1) break
            out.write(buffer, 0, read)
            downloaded += read
            bytesSinceLastEmit += read

            val nowNs = System.nanoTime()
            val elapsedMs = (nowNs - lastEmitNs) / 1_000_000L
            if (elapsedMs >= 200L) {
              val totalElapsedSec = ((nowNs - startTimeNs) / 1_000_000_000.0).coerceAtLeast(0.1)
              val sessionBytes = downloaded - startingOffset
              val speed = (sessionBytes / totalElapsedSec).toLong().coerceAtLeast(1L)
              val remainingBytes = (totalBytes - downloaded).coerceAtLeast(0L)
              val eta = if (totalBytes > 0L && speed > 0L) remainingBytes / speed else null

              if (!isAuxiliary) {
                updateState(
                  modelId,
                  ModelDownloadState.Downloading(
                    downloadedBytes = downloaded,
                    totalBytes = totalBytes,
                    bytesPerSecond = speed,
                    etaSeconds = eta,
                    statusTextAr = "جاري التنزيل...",
                  ),
                )
              } else {
                updateState(
                  modelId,
                  ModelDownloadState.Downloading(
                    downloadedBytes = 0L,
                    totalBytes = mainTotalBytes,
                    bytesPerSecond = speed,
                    etaSeconds = null,
                    statusTextAr = "جاري تنزيل Silero VAD...",
                  ),
                )
              }
              lastEmitNs = nowNs
              bytesSinceLastEmit = 0L
            }
          }
          out.flush()
        }
      }
      return serverSha
    }
  }

  private fun extractShaHeader(etag: String?, linkedEtag: String?): String? {
    val candidate = (linkedEtag ?: etag)?.trim()?.removeSurrounding("\"") ?: return null
    return candidate.takeIf {
      it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' }
    }
  }

  private fun getPartFile(modelId: String): File =
    File(catalogRepository.getDownloadsTempDir(), "$modelId.tar.bz2.part")

  private fun updateState(modelId: String, state: ModelDownloadState) {
    _states.update { current ->
      current.toMutableMap().apply { put(modelId, state) }
    }
  }

  companion object {
    fun defaultHttpClient(): OkHttpClient =
      OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
  }
}
