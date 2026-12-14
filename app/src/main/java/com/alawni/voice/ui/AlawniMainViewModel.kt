package com.alawni.voice.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.alawni.voice.AlawniVoiceApplication
import com.alawni.voice.database.TranscriptionEntity
import com.alawni.voice.models.ModelDownloadState
import com.alawni.voice.models.SpeechModelSpec
import com.alawni.voice.models.SupportedLanguage
import com.alawni.voice.services.VoiceRecognitionService
import com.alawni.voice.settings.AppSettings
import com.alawni.voice.speech.EngineLoadState
import com.alawni.voice.speech.MicStatus
import com.alawni.voice.speech.TranscriptSnapshot
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class AlawniMainViewModel(application: Application) : AndroidViewModel(application) {

  private val app = application as AlawniVoiceApplication
  private val catalogRepo = app.catalogRepository
  private val downloadManager = app.downloadManager
  private val speechEngine = app.speechEngineManager
  private val historyRepo = app.transcriptionRepository
  private val settingsRepo = app.settingsRepository
  private val networkMonitor = app.networkMonitor

  private val _catalogModels = MutableStateFlow<List<SpeechModelSpec>>(emptyList())
  val catalogModels: StateFlow<List<SpeechModelSpec>> = _catalogModels.asStateFlow()

  val downloadStates: StateFlow<Map<String, ModelDownloadState>> = downloadManager.states

  val settings: StateFlow<AppSettings> = settingsRepo.settingsFlow.stateIn(
    scope = viewModelScope,
    started = SharingStarted.Eagerly,
    initialValue = AppSettings(),
  )

  val micStatus: StateFlow<MicStatus> = speechEngine.micStatus
  val engineLoadState: StateFlow<EngineLoadState> = speechEngine.engineLoadState
  val activeModel: StateFlow<SpeechModelSpec?> = speechEngine.activeModel
  val activeLanguage: StateFlow<SupportedLanguage> = speechEngine.activeLanguage
  val transcript: StateFlow<TranscriptSnapshot> = speechEngine.transcript
  val audioLevel: StateFlow<Float> = speechEngine.audioLevel
  val engineError: StateFlow<String?> = speechEngine.errorMessage

  val isNetworkOnline: StateFlow<Boolean> = networkMonitor.isOnlineFlow.stateIn(
    scope = viewModelScope,
    started = SharingStarted.WhileSubscribed(5000),
    initialValue = networkMonitor.isCurrentlyOnline(),
  )

  private val _searchQuery = MutableStateFlow("")
  val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

  val historyItems: StateFlow<List<TranscriptionEntity>> = _searchQuery
    .flatMapLatest { q -> historyRepo.search(q) }
    .stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = emptyList(),
    )

  private val _uiMessage = MutableStateFlow<String?>(null)
  val uiMessage: StateFlow<String?> = _uiMessage.asStateFlow()

  val hasAnyInstalledModel: StateFlow<Boolean> = downloadStates
    .combine(settings) { states, _ ->
      states.values.any { it is ModelDownloadState.Installed }
    }
    .stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = false,
    )

  init {
    _catalogModels.value = catalogRepo.loadCatalog().models
    downloadManager.refreshAllStates()
    autoLoadDefaultModelIfAvailable()
  }

  private fun autoLoadDefaultModelIfAvailable() {
    viewModelScope.launch {
      settingsRepo.settingsFlow.collect { currentSettings ->
        val installedIds = downloadStates.value
          .filterValues { it is ModelDownloadState.Installed }
          .keys
        if (installedIds.isEmpty()) return@collect

        val lang = SupportedLanguage.fromCode(currentSettings.selectedLanguageCode)
        val preferredId = currentSettings.defaultModelId
          .takeIf { it in installedIds }
          ?: pickBestInstalledModelForLanguage(installedIds, lang)
          ?: installedIds.first()

        if (speechEngine.engineLoadState.value == EngineLoadState.UNLOADED) {
          val spec = _catalogModels.value.firstOrNull { it.id == preferredId }
          if (spec != null && spec.supports(lang.code)) {
            speechEngine.loadModel(preferredId, lang, currentSettings.cpuThreads)
          } else if (spec != null) {
            val fallbackLang = SupportedLanguage.fromCode(spec.primaryLanguage)
            speechEngine.loadModel(preferredId, fallbackLang, currentSettings.cpuThreads)
          }
        }
      }
    }
  }

  private fun pickBestInstalledModelForLanguage(
    installedIds: Set<String>,
    language: SupportedLanguage,
  ): String? {
    val models = _catalogModels.value.filter { it.id in installedIds && it.supports(language.code) }
    return models.firstOrNull { it.recommended }?.id ?: models.firstOrNull()?.id
  }

  fun startOrResumeDownload(modelId: String) {
    downloadManager.startOrResumeDownload(modelId)
  }

  fun pauseDownload(modelId: String) {
    downloadManager.pauseDownload(modelId)
  }

  fun deleteModel(modelId: String) {
    viewModelScope.launch {
      if (speechEngine.activeModel.value?.id == modelId) {
        stopDictation(saveToHistory = false)
        speechEngine.unloadEngine()
      }
      downloadManager.deleteModel(modelId)
      if (settings.value.defaultModelId == modelId) {
        settingsRepo.setDefaultModelId("")
      }
      _uiMessage.value = "تم حذف النموذج وتحرير المساحة"
    }
  }

  fun redownloadModel(modelId: String) {
    viewModelScope.launch {
      if (speechEngine.activeModel.value?.id == modelId) {
        stopDictation(saveToHistory = false)
        speechEngine.unloadEngine()
      }
      downloadManager.redownloadModel(modelId)
    }
  }

  fun setDefaultAndActivateModel(modelId: String) {
    viewModelScope.launch {
      val spec = _catalogModels.value.firstOrNull { it.id == modelId } ?: return@launch
      settingsRepo.setDefaultModelId(modelId)
      val currentLang = activeLanguage.value
      val targetLang = if (spec.supports(currentLang.code)) {
        currentLang
      } else {
        SupportedLanguage.fromCode(spec.primaryLanguage).also {
          settingsRepo.setSelectedLanguage(it.code)
        }
      }
      val result = speechEngine.loadModel(modelId, targetLang, settings.value.cpuThreads)
      if (result.isSuccess) {
        _uiMessage.value = "تم تفعيل ${spec.name}"
      } else {
        _uiMessage.value = result.exceptionOrNull()?.message ?: "تعذر تحميل النموذج"
      }
    }
  }

  fun selectLanguage(language: SupportedLanguage) {
    viewModelScope.launch {
      val wasListening = micStatus.value == MicStatus.LISTENING
      if (wasListening) {
        speechEngine.pauseListening()
      }
      settingsRepo.setSelectedLanguage(language.code)

      val installedIds = downloadStates.value
        .filterValues { it is ModelDownloadState.Installed }
        .keys

      val currentActive = speechEngine.activeModel.value
      val targetModelId = when {
        currentActive != null && currentActive.id in installedIds && currentActive.supports(language.code) ->
          currentActive.id
        else -> pickBestInstalledModelForLanguage(installedIds, language)
      }

      if (targetModelId == null) {
        _uiMessage.value = "لا يوجد نموذج مثبت يدعم ${language.displayNameAr}. يرجى تنزيله من إدارة الحزم."
        return@launch
      }

      val res = speechEngine.loadModel(targetModelId, language, settings.value.cpuThreads)
      if (res.isSuccess) {
        _uiMessage.value = "تم التحويل إلى ${language.displayNameAr}"
      } else {
        _uiMessage.value = res.exceptionOrNull()?.message
      }
    }
  }

  fun toggleMicListening() {
    when (micStatus.value) {
      MicStatus.LISTENING -> pauseDictation()
      MicStatus.READY, MicStatus.PAUSED, MicStatus.ERROR -> startDictation()
      MicStatus.PROCESSING -> Unit
    }
  }

  fun startDictation() {
    if (settings.value.useForegroundService) {
      VoiceRecognitionService.start(app)
    }
    speechEngine.startListening(
      onAutoStopped = {
        VoiceRecognitionService.stop(app)
      },
    )
  }

  fun pauseDictation() {
    viewModelScope.launch {
      speechEngine.pauseListening()
      VoiceRecognitionService.stop(app)
    }
  }

  fun stopDictation(saveToHistory: Boolean = settings.value.autoSaveHistory) {
    viewModelScope.launch {
      val sessionResult = speechEngine.stopListening()
      VoiceRecognitionService.stop(app)
      if (saveToHistory && sessionResult != null) {
        historyRepo.saveTranscription(
          text = sessionResult.text,
          languageCode = sessionResult.languageCode,
          durationMs = sessionResult.durationMs,
          modelName = sessionResult.modelName,
        )
        _uiMessage.value = "تم حفظ النص في السجل"
      }
    }
  }

  fun onAppBackgroundedOrStopped() {
    if (micStatus.value == MicStatus.LISTENING) {
      pauseDictation()
    }
  }

  fun updateManualTranscript(text: String) {
    speechEngine.updateManualText(text)
  }

  fun clearTranscript() {
    speechEngine.clearTranscript()
  }

  fun copyText(text: String) {
    if (text.isBlank()) return
    val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("Alawni Voice", text))
    _uiMessage.value = "تم نسخ النص إلى الحافظة"
  }

  fun shareText(context: Context, text: String) {
    if (text.isBlank()) return
    val intent = Intent(Intent.ACTION_SEND).apply {
      type = "text/plain"
      putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(intent, "مشاركة النص"))
  }

  fun updateSearchQuery(query: String) {
    _searchQuery.value = query
  }

  fun deleteHistoryItem(id: Long) {
    viewModelScope.launch {
      historyRepo.deleteById(id)
    }
  }

  fun deleteAllHistory() {
    viewModelScope.launch {
      historyRepo.clearAll()
      _uiMessage.value = "تم حذف جميع السجلات"
    }
  }

  fun exportHistoryTxt(context: Context, items: List<TranscriptionEntity>) {
    if (items.isEmpty()) {
      _uiMessage.value = "لا توجد سجلات لتصديرها"
      return
    }
    val content = historyRepo.formatAsTxtExport(items)
    val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
    val outFile = File(exportDir, "alawni_voice_history.txt")
    outFile.writeText(content)
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
      type = "text/plain"
      putExtra(Intent.EXTRA_STREAM, uri)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(shareIntent, "تصدير السجل بصيغة TXT"))
  }

  fun completeOnboarding() {
    viewModelScope.launch {
      settingsRepo.setOnboardingCompleted(true)
    }
  }

  fun setCpuThreads(threads: Int) {
    viewModelScope.launch {
      settingsRepo.setCpuThreads(threads)
      val active = activeModel.value
      if (active != null && micStatus.value != MicStatus.LISTENING) {
        speechEngine.unloadEngine()
        speechEngine.loadModel(active.id, activeLanguage.value, threads)
      }
    }
  }

  fun setAutoSaveHistory(enabled: Boolean) {
    viewModelScope.launch { settingsRepo.setAutoSaveHistory(enabled) }
  }

  fun setUseForegroundService(enabled: Boolean) {
    viewModelScope.launch { settingsRepo.setUseForegroundService(enabled) }
  }

  fun setKeepScreenOn(enabled: Boolean) {
    viewModelScope.launch { settingsRepo.setKeepScreenOn(enabled) }
  }

  fun wipeAllLocalData() {
    viewModelScope.launch {
      stopDictation(saveToHistory = false)
      speechEngine.unloadEngine()
      catalogModels.value.forEach { downloadManager.deleteModel(it.id) }
      catalogRepo.getModelsRootDir().deleteRecursively()
      historyRepo.clearAll()
      settingsRepo.clearAllPreferences()
      downloadManager.refreshAllStates()
      _uiMessage.value = "تم حذف جميع النماذج والسجلات والإعدادات المحلية"
    }
  }

  fun clearMessage() {
    _uiMessage.value = null
  }
}
