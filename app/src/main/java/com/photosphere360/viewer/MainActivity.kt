package com.photosphere360.viewer

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.photosphere360.viewer.model.PhotosphereItem
import com.photosphere360.viewer.model.SortField
import com.photosphere360.viewer.model.SortOrder
import com.photosphere360.viewer.scanner.StorageScanner
import com.photosphere360.viewer.ui.GalleryScreen
import com.photosphere360.viewer.ui.PermissionRequiredScreen
import com.photosphere360.viewer.ui.ViewerScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val context = LocalContext.current
                val lifecycleOwner = LocalLifecycleOwner.current
                val scope = rememberCoroutineScope()

                var hasPermission by remember { mutableStateOf(checkAllFilesPermission()) }
                var rawItems by remember { mutableStateOf<List<PhotosphereItem>>(emptyList()) }
                var isScanning by remember { mutableStateOf(false) }
                var scannedCount by remember { mutableIntStateOf(0) }
                var sortField by remember { mutableStateOf(SortField.DATE) }
                var sortOrder by remember { mutableStateOf(SortOrder.DESC) }
                var selectedItem by remember { mutableStateOf<PhotosphereItem?>(null) }

                val sortedItems = remember(rawItems, sortField, sortOrder) {
                    StorageScanner.sortItems(rawItems, sortField, sortOrder)
                }

                val legacyPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { granted ->
                    hasPermission = granted || checkAllFilesPermission()
                }

                fun startScan() {
                    if (isScanning) return
                    isScanning = true
                    scannedCount = 0
                    scope.launch {
                        try {
                            val found = StorageScanner.scanAllPhotospheres(context) { scanned, _ ->
                                scannedCount = scanned
                            }
                            rawItems = found
                        } finally {
                            isScanning = false
                        }
                    }
                }

                fun requestAllFilesPermission() {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        try {
                            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                                data = Uri.parse("package:$packageName")
                            }
                            startActivity(intent)
                        } catch (_: Throwable) {
                            val fallback = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                            startActivity(fallback)
                        }
                    } else {
                        legacyPermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                    }
                }

                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            hasPermission = checkAllFilesPermission()
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                LaunchedEffect(hasPermission) {
                    if (hasPermission && rawItems.isEmpty() && !isScanning) {
                        startScan()
                    }
                }

                when {
                    !hasPermission -> {
                        PermissionRequiredScreen(
                            onGrantPermission = { requestAllFilesPermission() }
                        )
                    }
                    selectedItem != null -> {
                        ViewerScreen(
                            item = selectedItem!!,
                            onBack = { selectedItem = null }
                        )
                    }
                    else -> {
                        GalleryScreen(
                            items = sortedItems,
                            isScanning = isScanning,
                            scannedCount = scannedCount,
                            sortField = sortField,
                            sortOrder = sortOrder,
                            onChangeSortField = { newField ->
                                sortField = newField
                            },
                            onToggleSortOrder = {
                                sortOrder = if (sortOrder == SortOrder.DESC) {
                                    SortOrder.ASC
                                } else {
                                    SortOrder.DESC
                                }
                            },
                            onRefresh = { startScan() },
                            onItemClick = { item -> selectedItem = item }
                        )
                    }
                }
            }
        }
    }

    private fun checkAllFilesPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }
}
