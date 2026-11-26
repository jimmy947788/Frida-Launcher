package com.cybersandeep.fridalauncher.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.cybersandeep.fridalauncher.utils.FridaUtils
import kotlinx.coroutines.launch

class FridaViewModel(application: Application) : AndroidViewModel(application) {

    enum class RootStatus {
        UNKNOWN,
        AVAILABLE,
        NOT_AVAILABLE,
        NON_ROOT_MODE
    }

    private val _statusMessage = MutableLiveData<String>()
    val statusMessage: LiveData<String> = _statusMessage

    private val _isLoading = MutableLiveData<Boolean>()
    val isLoading: LiveData<Boolean> = _isLoading

    private val _isServerInstalled = MutableLiveData<Boolean>()
    val isServerInstalled: LiveData<Boolean> = _isServerInstalled

    private val _isServerRunning = MutableLiveData<Boolean>()
    val isServerRunning: LiveData<Boolean> = _isServerRunning

    private val _installedVersion = MutableLiveData<String>()
    val installedVersion: LiveData<String> = _installedVersion

    private val _selectedFileLabel = MutableLiveData<String>()
    val selectedFileLabel: LiveData<String> = _selectedFileLabel

    private val _lastCustomFlags = MutableLiveData<String>()
    val lastCustomFlags: LiveData<String> = _lastCustomFlags

    private val preferences =
        application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private var pendingFileUri: Uri? = null
    private var pendingFileName: String? = null

    private val _rootAccessStatus = MutableLiveData<RootStatus>()
    val rootAccessStatus: LiveData<RootStatus> = _rootAccessStatus

    init {
        _isServerInstalled.value = false
        _isServerRunning.value = false
        _isLoading.value = false
        _rootAccessStatus.value = RootStatus.UNKNOWN
        _installedVersion.value = "Unknown"
        _selectedFileLabel.value = "No file selected"
        _lastCustomFlags.value = preferences.getString(KEY_LAST_CUSTOM_FLAGS, "").orEmpty()
    }

    fun checkStatus() {
        viewModelScope.launch {
            _isLoading.value = true
            _statusMessage.value = "Checking Frida server status..."

            try {
                val isInstalled = FridaUtils.isFridaServerInstalled()
                _isServerInstalled.value = isInstalled

                val installedVersion = FridaUtils.getInstalledFridaVersion()
                _installedVersion.value = installedVersion ?: "Unknown"

                if (isInstalled) {
                    _rootAccessStatus.value = RootStatus.AVAILABLE
                    val isRunning = FridaUtils.isFridaServerRunning()
                    _isServerRunning.value = isRunning

                    if (isRunning) {
                        _statusMessage.value = "Frida server ${_installedVersion.value} is installed and running"
                    } else {
                        _statusMessage.value = "Frida server ${_installedVersion.value} is installed but not running"
                    }
                } else {
                    _statusMessage.value = "Frida server is not installed"
                    _isServerRunning.value = false
                    _rootAccessStatus.value = RootStatus.NON_ROOT_MODE
                }
            } catch (e: Exception) {
                _rootAccessStatus.value = RootStatus.NOT_AVAILABLE
                _statusMessage.value = "Error checking status: ${e.message}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun hasPendingLocalFile(): Boolean {
        return pendingFileUri != null
    }

    fun setPendingLocalFile(uri: Uri, displayName: String) {
        pendingFileUri = uri
        pendingFileName = displayName
        _selectedFileLabel.value = displayName
        _statusMessage.value = "Selected local file: $displayName"
    }

    fun installPendingLocalFile(context: Context) {
        val uri = pendingFileUri
        val displayName = pendingFileName
        if (uri == null || displayName.isNullOrBlank()) {
            _statusMessage.value = "Choose a Frida server file first"
            return
        }

        viewModelScope.launch {
            _isLoading.value = true
            _statusMessage.value = "Reading $displayName..."

            try {
                if (FridaUtils.isFridaServerRunning()) {
                    _statusMessage.value = "Stopping the running server before replacing it..."
                    FridaUtils.stopFridaServer()
                    _isServerRunning.value = false
                }

                val imported = FridaUtils.importLocalFridaFile(context, uri, displayName)
                _statusMessage.value = "Installing ${imported.versionLabel}..."

                FridaUtils.installFridaServer(imported.file, imported.versionLabel)
                if (imported.file.exists()) {
                    imported.file.delete()
                }

                _statusMessage.value = "Frida server ${imported.versionLabel} installed. Tap Start to run it."
                _isServerInstalled.value = true
                _installedVersion.value = imported.versionLabel
                _isServerRunning.value = false
            } catch (e: Exception) {
                _statusMessage.value = "Could not use that file: ${e.message}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun startFridaServer() {
        viewModelScope.launch {
            _isLoading.value = true
            _statusMessage.value = "Starting Frida server..."

            try {
                val isStarted = FridaUtils.startFridaServer()

                if (isStarted) {
                    _statusMessage.value = "Frida server started successfully"
                    _isServerRunning.value = true
                } else {
                    _statusMessage.value = "Failed to start Frida server"
                }
            } catch (e: Exception) {
                _statusMessage.value = "Error starting Frida server: ${e.message}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun startFridaServerWithCustomFlags(flags: String) {
        val sanitizedFlags = sanitizeFlags(flags)
        _lastCustomFlags.value = sanitizedFlags
        preferences.edit().putString(KEY_LAST_CUSTOM_FLAGS, sanitizedFlags).apply()

        viewModelScope.launch {
            _isLoading.value = true
            _statusMessage.value = "Starting Frida server with custom flags: $sanitizedFlags"

            try {
                val isStarted = FridaUtils.startFridaServerWithFlags(sanitizedFlags)

                if (isStarted) {
                    _statusMessage.value = "Frida server started successfully with flags: $sanitizedFlags"
                    _isServerRunning.value = true
                } else {
                    _statusMessage.value = "Failed to start Frida server with flags: $sanitizedFlags"
                }
            } catch (e: Exception) {
                _statusMessage.value = "Error starting Frida server with flags: $sanitizedFlags - ${e.message}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    private fun sanitizeFlags(flags: String): String {
        return flags.replace(Regex("[;&|<>$`\\\\]"), "").trim()
    }

    fun stopFridaServer() {
        viewModelScope.launch {
            _isLoading.value = true
            _statusMessage.value = "Stopping Frida server..."

            try {
                val isStopped = FridaUtils.stopFridaServer()

                if (isStopped) {
                    _statusMessage.value = "Frida server stopped successfully"
                    _isServerRunning.value = false
                } else {
                    _statusMessage.value = "Failed to stop Frida server"
                }
            } catch (e: Exception) {
                _statusMessage.value = "Error stopping Frida server: ${e.message}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun uninstallFridaServer() {
        viewModelScope.launch {
            _isLoading.value = true
            _statusMessage.value = "Uninstalling Frida server..."

            try {
                val isUninstalled = FridaUtils.uninstallFridaServer()

                if (isUninstalled) {
                    _statusMessage.value = "Frida server uninstalled successfully"
                    _isServerInstalled.value = false
                    _isServerRunning.value = false
                } else {
                    _statusMessage.value = "Failed to uninstall Frida server"
                }
            } catch (e: Exception) {
                _statusMessage.value = "Error uninstalling Frida server: ${e.message}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        FridaUtils.closeSuProcess()
    }

    companion object {
        private const val PREFS_NAME = "frida_launcher"
        private const val KEY_LAST_CUSTOM_FLAGS = "last_custom_flags"
    }
}
