package com.cybersandeep.fridalauncher.utils

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

object FridaUtils {
    const val FRIDA_BINARY_PATH = "/data/local/tmp/frida-server"
    private const val FRIDA_VERSION_FILE = "/data/local/tmp/frida-version.txt"

    data class LocalFridaBinary(
        val file: File,
        val versionLabel: String
    )

    fun displayNameForUri(context: Context, uri: Uri): String {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) {
                    val name = cursor.getString(index)
                    if (!name.isNullOrBlank()) {
                        return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "frida-server"
    }

    fun versionLabelFromFileName(name: String): String {
        val match = Regex("""frida-server-(\d+\.\d+\.\d+)""").find(name)
        val label = match?.groupValues?.get(1) ?: name
        val cleaned = label.replace(Regex("[^A-Za-z0-9._+-]"), "_").take(80)
        return cleaned.ifBlank { "local" }
    }

    suspend fun importLocalFridaFile(context: Context, uri: Uri, displayName: String): LocalFridaBinary {
        return withContext(Dispatchers.IO) {
            val outputFile = File(context.filesDir, "frida-server")
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(outputFile).use { output ->
                        copyStream(input, output)
                    }
                } ?: throw IOException("Could not open the selected file")

                if (outputFile.length() == 0L || !isElf(outputFile)) {
                    throw IOException("Selected file is not an executable. Pick the frida-server binary itself.")
                }

                outputFile.setExecutable(true)
                LocalFridaBinary(outputFile, versionLabelFromFileName(displayName))
            } catch (e: Exception) {
                if (outputFile.exists()) {
                    outputFile.delete()
                }
                throw e
            }
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(8192)
        var bytesRead: Int
        while (input.read(buffer).also { bytesRead = it } != -1) {
            output.write(buffer, 0, bytesRead)
        }
    }

    private fun isElf(file: File): Boolean {
        return startsWith(file, byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
    }

    private fun startsWith(file: File, magic: ByteArray): Boolean {
        if (!file.exists() || file.length() < magic.size) {
            return false
        }
        FileInputStream(file).use { input ->
            val header = ByteArray(magic.size)
            if (input.read(header) != magic.size) {
                return false
            }
            return header.contentEquals(magic)
        }
    }

    fun getDeviceArchitecture(): String {
        return when (Build.SUPPORTED_ABIS[0]) {
            "armeabi-v7a" -> "arm"
            "arm64-v8a" -> "arm64"
            "x86" -> "x86"
            "x86_64" -> "x86_64"
            else -> "arm"
        }
    }

    suspend fun installFridaServer(fridaFile: File, version: String): Boolean {
        return withContext(Dispatchers.IO) {
            val copied = runSu(
                "cat > $FRIDA_BINARY_PATH && chmod 755 $FRIDA_BINARY_PATH",
                fridaFile
            )
            if (copied.exitCode != 0) {
                throw IOException(describeSuFailure(copied))
            }

            val saved = runSu("printf '%s\\n' '$version' > $FRIDA_VERSION_FILE")
            if (saved.exitCode != 0) {
                throw IOException(describeSuFailure(saved))
            }

            if (!isFridaServerInstalled()) {
                throw IOException("su finished, but $FRIDA_BINARY_PATH is still missing")
            }
            true
        }
    }

    suspend fun saveInstalledVersion(version: String): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                executeSuCommand("echo '$version' > $FRIDA_VERSION_FILE")
                return@withContext true
            } catch (e: Exception) {
                return@withContext false
            }
        }
    }

    suspend fun getInstalledFridaVersion(): String? {
        return withContext(Dispatchers.IO) {
            try {
                val checkResult = executeSuCommand("ls -la $FRIDA_VERSION_FILE")
                if (!checkResult.contains(FRIDA_VERSION_FILE) || checkResult.contains("No such file")) {
                    return@withContext null
                }

                val versionResult = executeSuCommand("cat $FRIDA_VERSION_FILE")
                if (versionResult.isNotEmpty()) {
                    return@withContext versionResult.trim()
                }

                return@withContext null
            } catch (e: Exception) {
                return@withContext null
            }
        }
    }

    suspend fun startFridaServer(): Boolean {
        return startFridaServerWithFlags("")
    }

    suspend fun startFridaServerWithFlags(flags: String): Boolean {
        return withContext(Dispatchers.IO) {
            if (isFridaServerRunning()) {
                return@withContext true
            }

            val extra = flags.replace(Regex("""(^|\s)(-D|--daemonize)(?=\s|$)"""), " ").trim()
            val flagPart = if (extra.isBlank()) "" else " $extra"
            // Keep BOOTCLASSPATH. Only drop the zygote sockets; frida aborts without
            // the classpath, and system_server crashes if those sockets are inherited.
            val command = "env -u ANDROID_SOCKET_zygote -u ANDROID_SOCKET_usap_pool_primary " +
                "-u ANDROID_SOCKET_usap_pool_secondary " +
                "$FRIDA_BINARY_PATH -D$flagPart"
            val result = runSu(command)
            if (result.exitCode != 0) {
                throw IOException(result.output.ifBlank { "su exited ${result.exitCode}" })
            }

            Thread.sleep(500)
            if (!isFridaServerRunning()) {
                throw IOException(result.output.ifBlank { "frida-server exited immediately" })
            }
            true
        }
    }

    suspend fun stopFridaServer(): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                executeSuCommand("kill -9 \$(ps -A | grep frida-server | awk '{ print \$2 }')")
                Thread.sleep(500)

                var isRunning = isFridaServerRunning()
                if (!isRunning) {
                    return@withContext true
                }

                executeSuCommand("kill -9 \$(pidof frida-server)")
                Thread.sleep(300)

                isRunning = isFridaServerRunning()
                if (!isRunning) {
                    return@withContext true
                }

                executeSuCommand("kill -9 \$(ps | grep frida-server | awk '{ print \$2 }')")
                Thread.sleep(300)

                isRunning = isFridaServerRunning()
                if (!isRunning) {
                    return@withContext true
                }

                executeSuCommand("pkill -9 -f frida-server")
                Thread.sleep(500)

                isRunning = isFridaServerRunning()
                return@withContext !isRunning
            } catch (e: Exception) {
                return@withContext false
            }
        }
    }

    private data class SuResult(val exitCode: Int, val output: String)

    fun closeSuProcess() {
    }

    fun executeSuCommand(command: String): String {
        return try {
            runSu(command).output
        } catch (e: Exception) {
            e.message ?: ""
        }
    }

    private fun runSu(command: String, stdinFile: File? = null): SuResult {
        val process = try {
            ProcessBuilder(listOf("/system/bin/su", "-c", command))
                .redirectErrorStream(true)
                .start()
        } catch (e: IOException) {
            throw IOException(
                "SukiSU is hiding su from this app. Open SukiSU, allow Frida Launcher, then tap Install again.",
                e
            )
        }

        val outputBuffer = StringBuilder()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().use { reader ->
                    outputBuffer.append(reader.readText())
                }
            } catch (e: Exception) {
            }
        }
        reader.start()

        try {
            if (stdinFile != null) {
                FileInputStream(stdinFile).use { input ->
                    process.outputStream.use { output ->
                        copyStream(input, output)
                    }
                }
            } else {
                process.outputStream.close()
            }
        } catch (e: IOException) {
            process.destroy()
            throw e
        }

        val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            process.waitFor(60, TimeUnit.SECONDS)
        } else {
            process.waitFor()
            true
        }
        reader.join(1000)
        val output = outputBuffer.toString()
        if (!finished) {
            process.destroy()
            throw IOException("su timed out. If SukiSU is asking for permission, allow Frida Launcher and try again.")
        }
        return SuResult(process.exitValue(), output.trim())
    }

    private fun describeSuFailure(result: SuResult): String {
        val output = result.output
        if (
            output.contains("not found", ignoreCase = true) ||
            output.contains("No such file", ignoreCase = true) ||
            output.contains("Permission denied", ignoreCase = true) ||
            output.isBlank()
        ) {
            return "SukiSU is hiding su from this app. Open SukiSU, allow Frida Launcher, then tap Install again."
        }
        return "su failed (${result.exitCode}): $output"
    }

    suspend fun isFridaServerInstalled(): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val result = executeSuCommand("ls -la $FRIDA_BINARY_PATH")
                val isInstalled = result.contains(FRIDA_BINARY_PATH) && !result.contains("No such file")
                return@withContext isInstalled
            } catch (e: Exception) {
                return@withContext false
            }
        }
    }

    suspend fun uninstallFridaServer(): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                if (isFridaServerRunning()) {
                    stopFridaServer()
                }

                executeSuCommand("rm -f $FRIDA_BINARY_PATH")
                executeSuCommand("rm -f $FRIDA_VERSION_FILE")

                val result = executeSuCommand("ls -la $FRIDA_BINARY_PATH")
                val isInstalled = result.contains(FRIDA_BINARY_PATH) && !result.contains("No such file")

                return@withContext !isInstalled
            } catch (e: Exception) {
                return@withContext false
            }
        }
    }

    suspend fun isFridaServerRunning(): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                var result = executeSuCommand("ps -A | grep frida-server")
                if (result.contains("frida-server")) {
                    return@withContext true
                }

                result = executeSuCommand("ps | grep frida-server")
                if (result.contains("frida-server")) {
                    return@withContext true
                }

                result = executeSuCommand("pidof frida-server")
                if (result.trim().isNotEmpty()) {
                    return@withContext true
                }

                return@withContext false
            } catch (e: Exception) {
                return@withContext false
            }
        }
    }

    fun isRootAvailable(): Boolean {
        return try {
            val result = runSu("id")
            result.exitCode == 0 && result.output.contains("uid=0")
        } catch (e: Exception) {
            false
        }
    }

    fun canUseNonRootMode(context: Context): Boolean {
        return try {
            val testFile = File(context.filesDir, "test.sh")
            FileOutputStream(testFile).use { output ->
                output.write("#!/system/bin/sh\necho 'test'\n".toByteArray())
            }
            testFile.setExecutable(true)
            val process = Runtime.getRuntime().exec(testFile.absolutePath)
            val exitValue = process.waitFor()
            val output = process.inputStream.bufferedReader().readText()
            testFile.delete()
            exitValue == 0 && output.contains("test")
        } catch (e: Exception) {
            false
        }
    }
}
