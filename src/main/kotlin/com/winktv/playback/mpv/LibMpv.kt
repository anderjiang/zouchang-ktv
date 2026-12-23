package com.winktv.playback.mpv

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import com.sun.jna.Structure
import com.sun.jna.ptr.DoubleByReference
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import com.winktv.data.storage.AppPaths
import java.io.File

interface LibMpvNative : Library {
    fun mpv_client_api_version(): Long
    fun mpv_error_string(error: Int): String?
    fun mpv_create(): Pointer?
    fun mpv_initialize(ctx: Pointer): Int
    fun mpv_terminate_destroy(ctx: Pointer)
    fun mpv_set_option(ctx: Pointer, name: String, format: Int, data: Pointer): Int
    fun mpv_set_option_string(ctx: Pointer, name: String, data: String): Int
    fun mpv_set_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int
    fun mpv_set_property_string(ctx: Pointer, name: String, data: String): Int
    fun mpv_get_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int
    fun mpv_get_property_string(ctx: Pointer, name: String): Pointer?
    fun mpv_command(ctx: Pointer, args: StringArray): Int
    fun mpv_command_string(ctx: Pointer, args: String): Int
    fun mpv_command_async(ctx: Pointer, replyUserdata: Long, args: StringArray): Int
    fun mpv_observe_property(ctx: Pointer, replyUserdata: Long, name: String, format: Int): Int
    fun mpv_wait_event(ctx: Pointer, timeout: Double): MpvEvent?
    fun mpv_wakeup(ctx: Pointer)
    fun mpv_free(data: Pointer?)
}

@Structure.FieldOrder("event_id", "error", "reply_userdata", "data")
open class MpvEvent : Structure() {
    @JvmField var event_id: Int = 0
    @JvmField var error: Int = 0
    @JvmField var reply_userdata: Long = 0L
    @JvmField var data: Pointer? = null
}

@Structure.FieldOrder("name", "format", "data")
open class MpvEventProperty(p: Pointer? = null) : Structure(p) {
    @JvmField var name: String? = null
    @JvmField var format: Int = 0
    @JvmField var data: Pointer? = null

    init {
        if (p != null) read()
    }
}

@Structure.FieldOrder("playlist_entry_id")
open class MpvEventStartFile(p: Pointer? = null) : Structure(p) {
    @JvmField var playlist_entry_id: Long = 0L

    init {
        if (p != null) read()
    }
}

@Structure.FieldOrder("reason", "error", "playlist_entry_id", "playlist_insert_id", "playlist_insert_num_entries")
open class MpvEventEndFile(p: Pointer? = null) : Structure(p) {
    @JvmField var reason: Int = 0
    @JvmField var error: Int = 0
    @JvmField var playlist_entry_id: Long = 0L
    @JvmField var playlist_insert_id: Long = 0L
    @JvmField var playlist_insert_num_entries: Int = 0

    init {
        if (p != null) read()
    }
}

object LibMpv {
    const val MPV_FORMAT_NONE = 0
    const val MPV_FORMAT_STRING = 1
    const val MPV_FORMAT_OSD_STRING = 2
    const val MPV_FORMAT_FLAG = 3
    const val MPV_FORMAT_INT64 = 4
    const val MPV_FORMAT_DOUBLE = 5

    const val MPV_EVENT_NONE = 0
    const val MPV_EVENT_SHUTDOWN = 1
    const val MPV_EVENT_LOG_MESSAGE = 2
    const val MPV_EVENT_START_FILE = 6
    const val MPV_EVENT_END_FILE = 7
    const val MPV_EVENT_FILE_LOADED = 8
    const val MPV_EVENT_SEEK = 20
    const val MPV_EVENT_PLAYBACK_RESTART = 21
    const val MPV_EVENT_PROPERTY_CHANGE = 22

    const val MPV_END_FILE_REASON_EOF = 0
    const val MPV_END_FILE_REASON_STOP = 2
    const val MPV_END_FILE_REASON_QUIT = 3
    const val MPV_END_FILE_REASON_ERROR = 4
    const val MPV_END_FILE_REASON_REDIRECT = 5

    private val JNA_UTF8_OPTIONS: Map<String, Any> = mapOf(
        Library.OPTION_STRING_ENCODING to "UTF-8"
    )

    @Volatile
    private var cachedLoadAttempted = false

    @Volatile
    private var cachedNative: LibMpvNative? = null

    @Volatile
    var loadedDllPath: String? = null
        private set

    @Volatile
    var loadError: String? = null
        private set

    fun instance(): LibMpvNative? {
        if (cachedLoadAttempted) return cachedNative
        synchronized(this) {
            if (cachedLoadAttempted) return cachedNative
            val candidates = AppPaths.nativeLibDirCandidates().flatMap { dir ->
                listOf(File(dir, "libmpv-2.dll"), File(dir, "mpv-2.dll"))
            }
            for (dll in candidates) {
                if (!dll.isFile) continue
                try {
                    val siblingVulkan = File(dll.parentFile, "vulkan-1.dll")
                    if (siblingVulkan.isFile) {
                        runCatching { System.load(siblingVulkan.absolutePath) }
                    }
                    val lib = Native.load(dll.absolutePath, LibMpvNative::class.java, JNA_UTF8_OPTIONS)
                    cachedNative = lib
                    loadedDllPath = dll.absolutePath
                    loadError = null
                    cachedLoadAttempted = true
                    return lib
                } catch (t: Throwable) {
                    loadError = "載入 ${dll.absolutePath} 失敗：${t.message}"
                }
            }
            // 最後嘗試系統 PATH
            for (name in listOf("libmpv-2", "mpv-2")) {
                try {
                    val lib = Native.load(name, LibMpvNative::class.java, JNA_UTF8_OPTIONS)
                    cachedNative = lib
                    loadedDllPath = name
                    loadError = null
                    cachedLoadAttempted = true
                    return lib
                } catch (t: Throwable) {
                    if (loadError == null) loadError = t.message
                }
            }
            cachedLoadAttempted = true
            return null
        }
    }

    fun isAvailable(): Boolean = instance() != null

    fun setLongProperty(lib: LibMpvNative, ctx: Pointer, name: String, value: Long): Int {
        val ref = LongByReference(value)
        return lib.mpv_set_property(ctx, name, MPV_FORMAT_INT64, ref.pointer)
    }

    fun setFlagProperty(lib: LibMpvNative, ctx: Pointer, name: String, value: Boolean): Int {
        val ref = IntByReference(if (value) 1 else 0)
        return lib.mpv_set_property(ctx, name, MPV_FORMAT_FLAG, ref.pointer)
    }

    fun setDoubleProperty(lib: LibMpvNative, ctx: Pointer, name: String, value: Double): Int {
        val ref = DoubleByReference(value)
        return lib.mpv_set_property(ctx, name, MPV_FORMAT_DOUBLE, ref.pointer)
    }

    fun getDoubleProperty(lib: LibMpvNative, ctx: Pointer, name: String): Double? {
        val ref = DoubleByReference()
        val err = lib.mpv_get_property(ctx, name, MPV_FORMAT_DOUBLE, ref.pointer)
        return if (err == 0) ref.value else null
    }

    fun getLongProperty(lib: LibMpvNative, ctx: Pointer, name: String): Long? {
        val ref = LongByReference()
        val err = lib.mpv_get_property(ctx, name, MPV_FORMAT_INT64, ref.pointer)
        return if (err == 0) ref.value else null
    }

    fun getStringProperty(lib: LibMpvNative, ctx: Pointer, name: String): String? {
        val ptr = lib.mpv_get_property_string(ctx, name) ?: return null
        return try {
            ptr.getString(0, "UTF-8")
        } finally {
            lib.mpv_free(ptr)
        }
    }

    fun command(lib: LibMpvNative, ctx: Pointer, vararg args: String): Int =
        lib.mpv_command(ctx, StringArray(args, "UTF-8"))

    fun commandAsync(lib: LibMpvNative, ctx: Pointer, userdata: Long, vararg args: String): Int =
        lib.mpv_command_async(ctx, userdata, StringArray(args, "UTF-8"))
}
