package com.example.sync

import android.app.AppOpsManager
import android.content.ClipData
import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.example.data.BackgroundAccessMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import moe.shizuku.server.IShizukuService
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

data class BridgeDiagnosticState(
    val shizukuInstalled: Boolean = false,
    val shizukuRunning: Boolean = false,
    val shizukuPermissionGranted: Boolean = false,
    val shizukuUid: Int = -1,
    val readClipboardAppOpAllowed: Boolean = false,
    val backgroundCaptureReady: Boolean = false,
    val activeMode: BackgroundAccessMode = BackgroundAccessMode.STANDARD,
    val lastCommandMessage: String? = null
)

object ShizukuBridge {
    private const val TAG = "ShizukuBridge"
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val SHIZUKU_PERMISSION_REQUEST_CODE = 4091
    private const val CLIP_LISTENER_DESCRIPTOR = "android.content.IOnPrimaryClipChangedListener"

    @Volatile
    var lastReadError: String? = null
        private set

    @Volatile
    private var hiddenApiExempted: Boolean = false

    private fun ensureHiddenApiExempted() {
        if (hiddenApiExempted) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                HiddenApiBypass.addHiddenApiExemptions("L", "")
                hiddenApiExempted = true
            }.onFailure {
                Log.w(TAG, "Failed to apply HiddenApiBypass exemptions", it)
            }
        } else {
            hiddenApiExempted = true
        }
    }

    fun isShizukuInstalled(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    SHIZUKU_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun isShizukuRunning(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasShizukuPermission(): Boolean {
        if (!isShizukuRunning()) return false
        return try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestShizukuPermission() {
        try {
            if (isShizukuRunning() && !hasShizukuPermission()) {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to request Shizuku permission", e)
        }
    }

    @Suppress("DEPRECATION")
    fun hasReadClipboardAppOp(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return true
        }
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    "android:read_clipboard",
                    Process.myUid(),
                    context.packageName
                )
            } else {
                appOps.checkOpNoThrow(
                    "android:read_clipboard",
                    Process.myUid(),
                    context.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (e: Throwable) {
            Log.w(TAG, "AppOps READ_CLIPBOARD check failed", e)
            false
        }
    }

    fun inspectState(context: Context, lastMessage: String? = null): BridgeDiagnosticState {
        val installed = isShizukuInstalled(context)
        val running = isShizukuRunning()
        val permGranted = hasShizukuPermission()
        val uid = if (running && permGranted) {
            try {
                Shizuku.getUid()
            } catch (_: Throwable) {
                -1
            }
        } else {
            -1
        }
        val appOpAllowed = hasReadClipboardAppOp(context)
        val shizukuReady = running && permGranted
        val bgReady = shizukuReady || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        val mode = when {
            shizukuReady -> BackgroundAccessMode.SHIZUKU
            appOpAllowed -> BackgroundAccessMode.ADB
            else -> BackgroundAccessMode.STANDARD
        }
        return BridgeDiagnosticState(
            shizukuInstalled = installed,
            shizukuRunning = running,
            shizukuPermissionGranted = permGranted,
            shizukuUid = uid,
            readClipboardAppOpAllowed = appOpAllowed,
            backgroundCaptureReady = bgReady,
            activeMode = mode,
            lastCommandMessage = lastMessage ?: lastReadError
        )
    }

    private fun getIClipboardService(): Any? {
        ensureHiddenApiExempted()
        val rawBinder = SystemServiceHelper.getSystemService("clipboard") ?: return null
        val wrappedBinder = ShizukuBinderWrapper(rawBinder)
        val stubClass = Class.forName("android.content.IClipboard\$Stub")
        return stubClass.getMethod("asInterface", IBinder::class.java)
            .invoke(null, wrappedBinder)
    }

    // Reflection over IClipboard is costly and the background monitor reads every second,
    // so resolve each method's overloads once per proxy class and reuse them.
    private val clipboardMethodCache = ConcurrentHashMap<Pair<Class<*>, String>, List<Method>>()

    private fun findClipboardMethods(service: Any, methodName: String): List<Method> {
        val key = service.javaClass to methodName
        clipboardMethodCache[key]?.let { return it }
        // Only cache successful lookups so a transient hidden-API failure can recover later.
        return resolveClipboardMethods(service, methodName).also {
            if (it.isNotEmpty()) clipboardMethodCache[key] = it
        }
    }

    private fun resolveClipboardMethods(service: Any, methodName: String): List<Method> {
        ensureHiddenApiExempted()
        val candidates = linkedSetOf<Method>()
        val targetClasses = buildList<Class<*>> {
            add(service.javaClass)
            runCatching { add(Class.forName("android.content.IClipboard\$Stub\$Proxy")) }
            runCatching { add(Class.forName("android.content.IClipboard")) }
        }
        for (clazz in targetClasses) {
            runCatching {
                clazz.declaredMethods.filterTo(candidates) { it.name == methodName }
            }
            runCatching {
                clazz.methods.filterTo(candidates) { it.name == methodName }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching {
                    HiddenApiBypass.getDeclaredMethods(clazz)
                        .filterIsInstance<Method>()
                        .filterTo(candidates) { it.name == methodName }
                }
            }
        }
        return candidates
            .onEach { runCatching { it.isAccessible = true } }
            .distinctBy { it.parameterTypes.toList() }
            .sortedByDescending { it.parameterTypes.size }
    }

    private fun currentUserId(): Int = Process.myUid() / 100000

    /**
     * Reads the system clipboard directly via Shizuku's privileged IClipboard binder,
     * bypassing Android 10+ background focus restrictions even when ClipBridge is closed.
     */
    fun readClipboardViaShizuku(context: Context): String? {
        val clipData = readClipDataViaShizuku() ?: return null
        // Image clips hold a content:// URI; coerceToText would turn that into the URI string.
        if (ClipContentReader.imageUriOf(clipData) != null) return null
        return clipData.getItemAt(0).coerceToText(context)?.toString()?.takeIf { it.isNotBlank() }
    }

    /** The raw primary clip, read through Shizuku's privileged IClipboard binder. */
    fun readClipDataViaShizuku(): ClipData? {
        if (!isShizukuRunning() || !hasShizukuPermission()) {
            lastReadError = null
            return null
        }
        return try {
            val service = getIClipboardService() ?: run {
                lastReadError = "IClipboard system service unavailable via Shizuku."
                return null
            }
            val primaryPkg = if (Shizuku.getUid() == 0) "android" else "com.android.shell"
            val fallbackPkg = if (primaryPkg == "android") "com.android.shell" else null
            val userId = currentUserId()
            val methods = findClipboardMethods(service, "getPrimaryClip")

            var lastThrowable: Throwable? = null
            for (method in methods) {
                val pkgsToTry = listOfNotNull(primaryPkg, fallbackPkg)
                for (callingPkg in pkgsToTry) {
                    try {
                        val args = buildClipboardArgs(method.parameterTypes, callingPkg, userId, clipData = null)
                        val clipData = method.invoke(service, *args) as? ClipData
                        lastReadError = null
                        if (clipData == null || clipData.itemCount <= 0) return null
                        return clipData
                    } catch (e: Throwable) {
                        lastThrowable = (e as? InvocationTargetException)?.targetException ?: e
                    }
                }
            }
            val msg = lastThrowable?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "No matching getPrimaryClip"
            lastReadError = "Shizuku clipboard read failed ($msg)"
            Log.w(TAG, lastReadError!!)
            null
        } catch (e: Throwable) {
            val cause = (e as? InvocationTargetException)?.targetException ?: e
            lastReadError = "Shizuku clipboard read error: ${cause.javaClass.simpleName}: ${cause.message}"
            Log.w(TAG, lastReadError!!, cause)
            null
        }
    }

    /**
     * Writes to the system clipboard via Shizuku's privileged IClipboard binder so incoming
     * clips from Windows/other devices update the clipboard even while ClipBridge is closed.
     */
    fun writeClipboardViaShizuku(text: String): Boolean {
        if (!isShizukuRunning() || !hasShizukuPermission()) return false
        return try {
            val service = getIClipboardService() ?: return false
            val primaryPkg = if (Shizuku.getUid() == 0) "android" else "com.android.shell"
            val fallbackPkg = if (primaryPkg == "android") "com.android.shell" else null
            val userId = currentUserId()
            val clip = newClipData(text)
            val methods = findClipboardMethods(service, "setPrimaryClip")

            for (method in methods) {
                for (callingPkg in listOfNotNull(primaryPkg, fallbackPkg)) {
                    try {
                        val args = buildClipboardArgs(method.parameterTypes, callingPkg, userId, clipData = clip)
                        method.invoke(service, *args)
                        return true
                    } catch (_: Throwable) {
                        // Try next overload/package if any
                    }
                }
            }
            false
        } catch (e: Throwable) {
            val cause = (e as? InvocationTargetException)?.targetException ?: e
            Log.w(TAG, "Shizuku IClipboard write failed: ${cause.message}")
            false
        }
    }

    /**
     * Receives IOnPrimaryClipChangedListener callbacks from the system clipboard. It is a plain
     * Binder that answers the AIDL transaction itself, so no hidden framework class has to be
     * subclassed. The interface is `oneway void dispatchPrimaryClipChanged()`, transaction 1.
     */
    private class ClipChangedBinder(private val onChange: () -> Unit) : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return when (code) {
                IBinder.FIRST_CALL_TRANSACTION -> {
                    runCatching { onChange() }.onFailure { Log.w(TAG, "Clip change callback failed", it) }
                    true
                }
                IBinder.INTERFACE_TRANSACTION -> {
                    reply?.writeString(CLIP_LISTENER_DESCRIPTOR)
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    /** A registered Shizuku clipboard listener; pass it to [unregisterClipChangedListener]. */
    class ClipListenerHandle internal constructor(internal val listener: Any)

    /**
     * Asks the system clipboard (as the Shizuku shell user) to call [onChange] whenever the
     * primary clip changes, so the app no longer has to read the clipboard every second.
     * Returns null when the platform doesn't allow it; callers should fall back to polling.
     * [onChange] runs on a binder thread.
     */
    fun registerClipChangedListener(onChange: () -> Unit): ClipListenerHandle? {
        if (!isShizukuRunning() || !hasShizukuPermission()) return null
        return try {
            val service = getIClipboardService() ?: return null
            val listenerType = Class.forName(CLIP_LISTENER_DESCRIPTOR)
            val listener = Class.forName("$CLIP_LISTENER_DESCRIPTOR\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, ClipChangedBinder(onChange)) ?: return null
            if (invokeListenerMethod(service, "addPrimaryClipChangedListener", listenerType, listener)) {
                ClipListenerHandle(listener)
            } else {
                null
            }
        } catch (e: Throwable) {
            val cause = (e as? InvocationTargetException)?.targetException ?: e
            Log.w(TAG, "Shizuku clip listener unavailable: ${cause.javaClass.simpleName}: ${cause.message}")
            null
        }
    }

    fun unregisterClipChangedListener(handle: ClipListenerHandle) {
        runCatching {
            val service = getIClipboardService() ?: return
            val listenerType = Class.forName(CLIP_LISTENER_DESCRIPTOR)
            invokeListenerMethod(service, "removePrimaryClipChangedListener", listenerType, handle.listener)
        }.onFailure { Log.w(TAG, "Failed to remove Shizuku clip listener", it) }
    }

    private fun invokeListenerMethod(
        service: Any,
        methodName: String,
        listenerType: Class<*>,
        listener: Any
    ): Boolean {
        val primaryPkg = if (Shizuku.getUid() == 0) "android" else "com.android.shell"
        val fallbackPkg = if (primaryPkg == "android") "com.android.shell" else null
        val userId = currentUserId()
        for (method in findClipboardMethods(service, methodName)) {
            if (method.parameterTypes.none { it == listenerType }) continue
            for (callingPkg in listOfNotNull(primaryPkg, fallbackPkg)) {
                try {
                    val args = buildClipboardArgs(
                        method.parameterTypes, callingPkg, userId, clipData = null,
                        listenerType = listenerType, listener = listener
                    )
                    method.invoke(service, *args)
                    return true
                } catch (_: Throwable) {
                    // Try the next overload/package.
                }
            }
        }
        return false
    }

    private fun buildClipboardArgs(
        paramTypes: Array<Class<*>>,
        callingPkg: String,
        userId: Int,
        clipData: ClipData?,
        listenerType: Class<*>? = null,
        listener: Any? = null
    ): Array<Any?> {
        val args = arrayOfNulls<Any?>(paramTypes.size)
        var stringIdx = 0
        var intIdx = 0
        for (i in paramTypes.indices) {
            val type = paramTypes[i]
            when {
                type == ClipData::class.java -> args[i] = clipData
                listenerType != null && type == listenerType -> args[i] = listener
                type == String::class.java -> {
                    args[i] = if (stringIdx == 0) callingPkg else null
                    stringIdx++
                }
                type == Int::class.javaPrimitiveType || type == Int::class.java -> {
                    args[i] = if (intIdx == 0) userId else 0
                    intIdx++
                }
                type == Boolean::class.javaPrimitiveType || type == Boolean::class.java -> {
                    args[i] = false
                }
                else -> args[i] = null
            }
        }
        return args
    }

    suspend fun grantBackgroundClipboardViaShizuku(context: Context): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                if (!isShizukuRunning()) {
                    return@withContext Result.failure(IllegalStateException("Shizuku service is not running."))
                }
                if (!hasShizukuPermission()) {
                    return@withContext Result.failure(IllegalStateException("Shizuku permission has not been granted yet."))
                }
                val binder = Shizuku.getBinder()
                    ?: return@withContext Result.failure(IllegalStateException("Shizuku binder unavailable."))
                val service = IShizukuService.Stub.asInterface(binder)
                val pkg = context.packageName
                val command =
                    "cmd appops set $pkg READ_CLIPBOARD allow && " +
                        "cmd appops set $pkg WRITE_CLIPBOARD allow && " +
                        "dumpsys deviceidle whitelist +$pkg"
                val remoteProcess = service.newProcess(arrayOf("sh", "-c", command), null, null)
                val (exitCode, stdout, stderr) = try {
                    coroutineScope {
                        val stdoutDeferred = async(Dispatchers.IO) {
                            runCatching {
                                ParcelFileDescriptor.AutoCloseInputStream(remoteProcess.inputStream)
                                    .bufferedReader().use { it.readText().trim() }
                            }.getOrDefault("")
                        }
                        val stderrDeferred = async(Dispatchers.IO) {
                            runCatching {
                                ParcelFileDescriptor.AutoCloseInputStream(remoteProcess.errorStream)
                                    .bufferedReader().use { it.readText().trim() }
                            }.getOrDefault("")
                        }
                        val code = remoteProcess.waitFor()
                        Triple(code, stdoutDeferred.await(), stderrDeferred.await())
                    }
                } finally {
                    runCatching { remoteProcess.destroy() }
                }

                val appOpOk = hasReadClipboardAppOp(context)
                if (exitCode == 0 || appOpOk) {
                    val testRead = readClipboardViaShizuku(context)
                    val note = if (lastReadError != null) {
                        "AppOps granted, but test read warned: $lastReadError"
                    } else if (testRead != null) {
                        "Shizuku background sync active & verified."
                    } else {
                        "Shizuku background clipboard sync & AppOps active."
                    }
                    Result.success(note)
                } else {
                    Result.failure(
                        IllegalStateException(
                            stderr.ifBlank { stdout.ifBlank { "Shizuku command exited with code $exitCode" } }
                        )
                    )
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Shizuku grant failed", e)
                Result.failure(e)
            }
        }

    fun adbGrantCommand(packageName: String): String =
        "adb shell cmd appops set $packageName READ_CLIPBOARD allow"

    fun adbBatteryWhitelistCommand(packageName: String): String =
        "adb shell dumpsys deviceidle whitelist +$packageName"

    fun adbStartShizukuCommand(): String =
        "adb shell '\$(dirname \$(pm path moe.shizuku.privileged.api | cut -d: -f2))/lib/*/libshizuku.so'"
}
