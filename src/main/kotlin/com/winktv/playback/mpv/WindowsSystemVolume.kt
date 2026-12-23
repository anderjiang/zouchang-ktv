package com.winktv.playback.mpv

import com.sun.jna.Function
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.WTypes
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.ptr.FloatByReference
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Windows 系統主音量控制：
 * 優先透過 Core Audio COM (`IMMDeviceEnumerator` -> `IAudioEndpointVolume`) 直接讀寫 Windows 主喇叭音量；
 * 所有 COM 呼叫統一在專用單一 MTA 背景執行緒執行，避免干擾 Swing EDT (STA) 或阻塞渲染/事件執行緒；
 * 若在無音效裝置或受限環境下 COM 失敗，則降級至 WinMM `waveOut`。
 */
object WindowsSystemVolume {
    private val CLSID_MMDeviceEnumerator = Guid.CLSID("{BCDE0395-E52F-467C-8E3D-C4579291692E}")
    private val IID_IMMDeviceEnumerator = Guid.IID("{A95664D2-9614-4F35-A746-DE8DB63617E6}")
    private val IID_IAudioEndpointVolume = Guid.IID("{5CDF2C82-841E-4546-9722-0CF74078229A}")

    private const val CLSCTX_ALL = 0x17
    private const val E_RENDER = 0
    private const val E_MULTIMEDIA = 1
    private const val COM_TIMEOUT_MS = 1500L

    private interface WinMm : StdCallLibrary {
        fun waveOutGetVolume(hwo: Pointer?, pdwVolume: IntByReference): Int
        fun waveOutSetVolume(hwo: Pointer?, dwVolume: Int): Int

        companion object {
            val INSTANCE: WinMm? = runCatching {
                Native.load("winmm", WinMm::class.java, W32APIOptions.DEFAULT_OPTIONS)
            }.getOrNull()
        }
    }

    private val comExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "winktv-com-volume").apply { isDaemon = true }
    }
    private val pendingAsyncTarget = AtomicInteger(-1)
    private val pollInFlight = AtomicBoolean(false)
    private var comThreadInitialized = false

    @Volatile
    private var cachedVolume: Int = 50

    fun getCachedVolumePercent(): Int = cachedVolume

    fun getMasterVolumePercent(): Int {
        if (!pollInFlight.compareAndSet(false, true)) return cachedVolume
        val future = runCatching {
            comExecutor.submit<Int> {
                try {
                    getMasterVolumePercentDirect()
                } finally {
                    pollInFlight.set(false)
                }
            }
        }.getOrElse {
            pollInFlight.set(false)
            return cachedVolume
        }
        return runCatching {
            future.get(COM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.getOrElse {
            runCatching { future.cancel(true) }
            cachedVolume
        }
    }

    fun setMasterVolumePercent(percent: Int): Int {
        val clamped = percent.coerceIn(0, 100)
        cachedVolume = clamped
        val future = runCatching {
            comExecutor.submit<Int> { setMasterVolumePercentDirect(clamped) }
        }.getOrElse { return clamped }
        return runCatching {
            future.get(COM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.getOrElse {
            runCatching { future.cancel(true) }
            clamped
        }
    }

    fun setMasterVolumePercentAsync(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        cachedVolume = clamped
        val prev = pendingAsyncTarget.getAndSet(clamped)
        if (prev < 0) {
            comExecutor.execute {
                while (true) {
                    val target = pendingAsyncTarget.getAndSet(-1)
                    if (target < 0) break
                    setMasterVolumePercentDirect(target)
                }
            }
        }
    }

    private fun getMasterVolumePercentDirect(): Int {
        val comVol = withEndpointVolume { endpoint ->
            val levelRef = FloatByReference()
            // IAudioEndpointVolume::GetMasterVolumeLevelScalar is vtable index 9
            val hr = comCall(endpoint, 9, levelRef.pointer)
            if (hr >= 0) (levelRef.value * 100.0f).roundToInt().coerceIn(0, 100) else null
        }
        if (comVol != null) {
            cachedVolume = comVol
            return comVol
        }

        val winMm = WinMm.INSTANCE
        if (winMm != null) {
            val ref = IntByReference()
            val rc = runCatching { winMm.waveOutGetVolume(null, ref) }.getOrDefault(-1)
            if (rc == 0) {
                val raw = ref.value
                val left = raw and 0xFFFF
                val right = (raw ushr 16) and 0xFFFF
                cachedVolume = (((left + right) / 2.0 / 65535.0) * 100.0).roundToInt().coerceIn(0, 100)
            }
        }
        return cachedVolume
    }

    private fun setMasterVolumePercentDirect(clamped: Int): Int {
        cachedVolume = clamped
        val appliedCom = withEndpointVolume { endpoint ->
            // IAudioEndpointVolume::SetMasterVolumeLevelScalar is vtable index 7
            val hr = comCall(endpoint, 7, clamped / 100.0f, Pointer.NULL)
            if (hr >= 0 && clamped > 0) {
                // IAudioEndpointVolume::SetMute(FALSE, NULL) is vtable index 14
                comCall(endpoint, 14, 0, Pointer.NULL)
            }
            hr >= 0
        } ?: false

        if (!appliedCom) {
            val winMm = WinMm.INSTANCE
            if (winMm != null) {
                val level = ((clamped / 100.0) * 65535.0).roundToInt().coerceIn(0, 65535)
                val packed = (level shl 16) or level
                runCatching { winMm.waveOutSetVolume(null, packed) }
            }
        }
        return clamped
    }

    private inline fun <T> withEndpointVolume(block: (Pointer) -> T?): T? {
        var enumerator: Pointer? = null
        var device: Pointer? = null
        var endpoint: Pointer? = null
        return try {
            if (!comThreadInitialized) {
                Ole32.INSTANCE.CoInitializeEx(Pointer.NULL, Ole32.COINIT_MULTITHREADED)
                comThreadInitialized = true
            }
            val enumRef = PointerByReference()
            val hrCreate = Ole32.INSTANCE.CoCreateInstance(
                CLSID_MMDeviceEnumerator,
                Pointer.NULL,
                CLSCTX_ALL,
                IID_IMMDeviceEnumerator,
                enumRef
            )
            if (hrCreate.toInt() < 0) return null
            enumerator = enumRef.value ?: return null

            val devRef = PointerByReference()
            // IMMDeviceEnumerator::GetDefaultAudioEndpoint is vtable index 4
            val hrDev = comCall(enumerator, 4, E_RENDER, E_MULTIMEDIA, devRef.pointer)
            if (hrDev < 0) return null
            device = devRef.value ?: return null

            val epRef = PointerByReference()
            // IMMDevice::Activate is vtable index 3
            val hrAct = comCall(device, 3, IID_IAudioEndpointVolume, CLSCTX_ALL, Pointer.NULL, epRef.pointer)
            if (hrAct < 0) return null
            endpoint = epRef.value ?: return null

            block(endpoint)
        } catch (_: Throwable) {
            null
        } finally {
            endpoint?.let { runCatching { comRelease(it) } }
            device?.let { runCatching { comRelease(it) } }
            enumerator?.let { runCatching { comRelease(it) } }
        }
    }

    private fun comCall(instance: Pointer, vtableIndex: Int, vararg args: Any?): Int {
        val vtable = instance.getPointer(0)
        val fnPtr = vtable.getPointer(vtableIndex.toLong() * Native.POINTER_SIZE)
        val fn = Function.getFunction(fnPtr, Function.ALT_CONVENTION)
        val fullArgs = Array<Any?>(args.size + 1) { i -> if (i == 0) instance else args[i - 1] }
        return fn.invokeInt(fullArgs)
    }

    private fun comRelease(instance: Pointer) {
        comCall(instance, 2)
    }
}
