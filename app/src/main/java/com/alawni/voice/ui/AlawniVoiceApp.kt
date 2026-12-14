package com.alawni.voice.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.alawni.voice.speech.MicStatus
import com.alawni.voice.ui.screens.HistoryScreen
import com.alawni.voice.ui.screens.HomeDictationScreen
import com.alawni.voice.ui.screens.ModelsManagerScreen
import com.alawni.voice.ui.screens.OnboardingScreen
import com.alawni.voice.ui.screens.SettingsScreen
import com.alawni.voice.ui.theme.AlawniTheme
import com.example.R

enum class AlawniDestination(
  val route: String,
  val labelAr: String,
  val selectedIcon: ImageVector,
  val unselectedIcon: ImageVector,
) {
  HOME("home", "الإملاء", Icons.Rounded.Mic, Icons.Outlined.Mic),
  MODELS("models", "الحزم", Icons.Rounded.CloudDownload, Icons.Outlined.CloudDownload),
  HISTORY("history", "السجل", Icons.Rounded.History, Icons.Outlined.History),
  SETTINGS("settings", "الإعدادات", Icons.Rounded.Settings, Icons.Outlined.Settings),
}

private const val ROUTE_ONBOARDING = "onboarding"

@Composable
fun AlawniVoiceApp(
  viewModel: AlawniMainViewModel = viewModel(),
) {
  val context = LocalContext.current
  val activity = context as? ComponentActivity
  val navController = rememberNavController()
  val snackbarHostState = remember { SnackbarHostState() }

  val catalogModels by viewModel.catalogModels.collectAsStateWithLifecycle()
  val downloadStates by viewModel.downloadStates.collectAsStateWithLifecycle()
  val settings by viewModel.settings.collectAsStateWithLifecycle()
  val micStatus by viewModel.micStatus.collectAsStateWithLifecycle()
  val engineLoadState by viewModel.engineLoadState.collectAsStateWithLifecycle()
  val activeModel by viewModel.activeModel.collectAsStateWithLifecycle()
  val activeLanguage by viewModel.activeLanguage.collectAsStateWithLifecycle()
  val transcript by viewModel.transcript.collectAsStateWithLifecycle()
  val audioLevel by viewModel.audioLevel.collectAsStateWithLifecycle()
  val engineError by viewModel.engineError.collectAsStateWithLifecycle()
  val isOnline by viewModel.isNetworkOnline.collectAsStateWithLifecycle()
  val historyItems by viewModel.historyItems.collectAsStateWithLifecycle()
  val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
  val uiMessage by viewModel.uiMessage.collectAsStateWithLifecycle()
  val hasInstalledModel by viewModel.hasAnyInstalledModel.collectAsStateWithLifecycle()

  var showMicPermissionDialog by remember { mutableStateOf(false) }

  val notificationLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestPermission(),
  ) { /* Optional notification permission handled gracefully */ }

  val micPermissionLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestPermission(),
  ) { granted ->
    if (granted) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        settings.useForegroundService &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
      ) {
        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
      }
      viewModel.toggleMicListening()
    } else {
      showMicPermissionDialog = true
    }
  }

  LaunchedEffect(uiMessage) {
    val msg = uiMessage
    if (!msg.isNullOrBlank()) {
      snackbarHostState.showSnackbar(msg)
      viewModel.clearMessage()
    }
  }

  DisposableEffect(settings.keepScreenOn, micStatus, activity) {
    if (activity != null && settings.keepScreenOn && micStatus == MicStatus.LISTENING) {
      activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    onDispose {
      activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
  }

  val requestMicAndToggle = {
    val hasMic = ContextCompat.checkSelfPermission(
      context,
      Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED
    if (hasMic) {
      viewModel.toggleMicListening()
    } else {
      micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }
  }

  if (showMicPermissionDialog) {
    AlertDialog(
      onDismissRequest = { showMicPermissionDialog = false },
      title = { Text("إذن الميكروفون مطلوب") },
      text = { Text(stringResource(R.string.mic_permission_rationale)) },
      confirmButton = {
        TextButton(
          onClick = {
            showMicPermissionDialog = false
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
          },
        ) { Text("منح الإذن") }
      },
      dismissButton = {
        TextButton(onClick = { showMicPermissionDialog = false }) { Text("لاحقاً") }
      },
    )
  }

  val startDestination = remember(settings.onboardingCompleted, hasInstalledModel) {
    if (!settings.onboardingCompleted && !hasInstalledModel) {
      ROUTE_ONBOARDING
    } else {
      AlawniDestination.HOME.route
    }
  }

  val backStackEntry by navController.currentBackStackEntryAsState()
  val currentRoute = backStackEntry?.destination?.route ?: startDestination
  val showNavChrome = currentRoute != ROUTE_ONBOARDING

  AlawniTheme {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
      BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        Scaffold(
          contentWindowInsets = WindowInsets(0, 0, 0, 0),
          snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
          bottomBar = {
            if (showNavChrome && !useNavigationRail) {
              NavigationBar {
                AlawniDestination.entries.forEach { dest ->
                  val selected = currentRoute == dest.route
                  NavigationBarItem(
                    selected = selected,
                    onClick = {
                      navController.navigate(dest.route) {
                        popUpTo(navController.graph.findStartDestination().id) {
                          saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                      }
                    },
                    icon = {
                      Icon(
                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                        contentDescription = dest.labelAr,
                      )
                    },
                    label = { Text(dest.labelAr) },
                    modifier = Modifier.testTag("nav_${dest.route}"),
                  )
                }
              }
            }
          },
        ) { innerPadding ->
          Row(
            modifier = Modifier
              .fillMaxSize()
              .padding(innerPadding),
          ) {
            if (showNavChrome && useNavigationRail) {
              NavigationRail {
                AlawniDestination.entries.forEach { dest ->
                  val selected = currentRoute == dest.route
                  NavigationRailItem(
                    selected = selected,
                    onClick = {
                      navController.navigate(dest.route) {
                        popUpTo(navController.graph.findStartDestination().id) {
                          saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                      }
                    },
                    icon = {
                      Icon(
                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                        contentDescription = dest.labelAr,
                      )
                    },
                    label = { Text(dest.labelAr) },
                    modifier = Modifier.testTag("rail_${dest.route}"),
                  )
                }
              }
            }

            NavHost(
              navController = navController,
              startDestination = startDestination,
              modifier = Modifier
                .weight(1f)
                .widthIn(max = 720.dp)
                .align(Alignment.CenterVertically),
            ) {
              composable(ROUTE_ONBOARDING) {
                OnboardingScreen(
                  models = catalogModels,
                  downloadStates = downloadStates,
                  hasInstalledModel = hasInstalledModel,
                  onDownload = viewModel::startOrResumeDownload,
                  onPause = viewModel::pauseDownload,
                  onDelete = viewModel::deleteModel,
                  onRedownload = viewModel::redownloadModel,
                  onActivateAndProceed = { modelId ->
                    viewModel.setDefaultAndActivateModel(modelId)
                    viewModel.completeOnboarding()
                    navController.navigate(AlawniDestination.HOME.route) {
                      popUpTo(ROUTE_ONBOARDING) { inclusive = true }
                    }
                  },
                  onContinueToApp = {
                    viewModel.completeOnboarding()
                    navController.navigate(AlawniDestination.HOME.route) {
                      popUpTo(ROUTE_ONBOARDING) { inclusive = true }
                    }
                  },
                )
              }

              composable(AlawniDestination.HOME.route) {
                HomeDictationScreen(
                  micStatus = micStatus,
                  engineLoadState = engineLoadState,
                  activeModel = activeModel,
                  activeLanguage = activeLanguage,
                  transcript = transcript,
                  audioLevel = audioLevel,
                  engineError = engineError,
                  hasInstalledModel = hasInstalledModel,
                  onSelectLanguage = viewModel::selectLanguage,
                  onMicToggle = requestMicAndToggle,
                  onStopAndSave = { viewModel.stopDictation() },
                  onCopy = { viewModel.copyText(transcript.fullText) },
                  onShare = { viewModel.shareText(context, transcript.fullText) },
                  onClear = viewModel::clearTranscript,
                  onManualTextChange = viewModel::updateManualTranscript,
                  onOpenModels = {
                    navController.navigate(AlawniDestination.MODELS.route) {
                      launchSingleTop = true
                    }
                  },
                )
              }

              composable(AlawniDestination.MODELS.route) {
                ModelsManagerScreen(
                  models = catalogModels,
                  downloadStates = downloadStates,
                  activeModelId = activeModel?.id,
                  defaultModelId = settings.defaultModelId,
                  isOnline = isOnline,
                  onDownload = viewModel::startOrResumeDownload,
                  onPause = viewModel::pauseDownload,
                  onDelete = viewModel::deleteModel,
                  onRedownload = viewModel::redownloadModel,
                  onSetDefaultAndActivate = viewModel::setDefaultAndActivateModel,
                )
              }

              composable(AlawniDestination.HISTORY.route) {
                HistoryScreen(
                  items = historyItems,
                  searchQuery = searchQuery,
                  onSearchQueryChange = viewModel::updateSearchQuery,
                  onCopyItem = viewModel::copyText,
                  onShareItem = { text -> viewModel.shareText(context, text) },
                  onDeleteItem = viewModel::deleteHistoryItem,
                  onDeleteAll = viewModel::deleteAllHistory,
                  onExportTxt = { viewModel.exportHistoryTxt(context, historyItems) },
                )
              }

              composable(AlawniDestination.SETTINGS.route) {
                SettingsScreen(
                  settings = settings,
                  onSetCpuThreads = viewModel::setCpuThreads,
                  onSetAutoSaveHistory = viewModel::setAutoSaveHistory,
                  onSetUseForegroundService = viewModel::setUseForegroundService,
                  onSetKeepScreenOn = viewModel::setKeepScreenOn,
                  onWipeAllLocalData = viewModel::wipeAllLocalData,
                )
              }
            }
          }
        }
      }
    }
  }
}
