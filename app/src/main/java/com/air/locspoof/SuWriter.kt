package com.air.locspoof

import android.util.Log
import java.io.BufferedWriter
import java.io.OutputStreamWriter

/**
 * 持久化 `su` 会话。
 *
 * 录制 / 重演期间每秒都要写 `Settings.Secure`，如果每次都起一个新 `su` 进程，
 * Magisk 的授权弹窗会刷屏、主线程也会被拖慢。这里复用同一个 root shell：
 * 首次 `write` 时拉起进程，结束时 `close` 统一退出。
 */
class SuWriter {

    private var proc: Process? = null
    private var writer: BufferedWriter? = null

    /** 写入一条 shell 命令；失败返回 false 并自动重置会话（下次重新申请 root）。 */
    fun write(cmd: String): Boolean = runCatching {
        if (proc == null || writer == null) {
            val p = ProcessBuilder("su").redirectErrorStream(true).start()
            proc = p
            writer = BufferedWriter(OutputStreamWriter(p.outputStream))
        }
        writer!!.write(cmd)
        writer!!.newLine()
        writer!!.flush()
        true
    }.onFailure {
        Log.w(TAG, "su write failed: ${it.message}")
        close()
    }.getOrDefault(false)

    fun close() {
        runCatching {
            writer?.write("exit")
            writer?.newLine()
            writer?.flush()
        }
        runCatching { writer?.close() }
        runCatching { proc?.destroy() }
        writer = null
        proc = null
    }

    private companion object {
        const val TAG = "locationmask/Su"
    }
}
