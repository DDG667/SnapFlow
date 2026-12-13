package dev.cplusdroid.screenshot

import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight `app_process` entry point launched under `su` for zero-fling
 * `TouchInjector` glide swipes with instant `CANCEL` interruption over stdin.
 */
@Keep
object PrivilegedRootMain {

    private const val CMD_QUIT = "__QUIT__"

    @JvmStatic
    fun main(args: Array<String>) {
        val cancelled = AtomicBoolean(false)
        val queue = LinkedBlockingQueue<String>()

        val readerThread = Thread({
            try {
                BufferedReader(InputStreamReader(System.`in`)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed == "CANCEL") {
                            cancelled.set(true)
                        } else if (trimmed == "QUIT") {
                            cancelled.set(true)
                            queue.offer(CMD_QUIT)
                            break
                        } else if (trimmed.isNotEmpty()) {
                            queue.offer(trimmed)
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                cancelled.set(true)
                queue.offer(CMD_QUIT)
            }
        }, "root-stdin-reader").apply {
            isDaemon = true
            start()
        }

        // Signal readiness to parent RootCaptureBackend
        println("READY")
        System.out.flush()

        while (true) {
            val cmd = try {
                queue.take()
            } catch (_: InterruptedException) {
                break
            }
            if (cmd == CMD_QUIT) break

            val parts = cmd.split(' ')
            if (parts.firstOrNull() == "SWIPE" && parts.size >= 7) {
                val x = parts[1].toFloatOrNull()
                val yStart = parts[2].toFloatOrNull()
                val yEnd = parts[3].toFloatOrNull()
                val glideMs = parts[4].toLongOrNull()
                val holdMs = parts[5].toLongOrNull()
                val screenW = parts[6].toIntOrNull()
                if (x == null || yStart == null || yEnd == null ||
                    glideMs == null || holdMs == null || screenW == null
                ) {
                    println("ERR")
                    System.out.flush()
                    continue
                }
                cancelled.set(false)
                val ok = TouchInjector.performGlideSwipe(
                    x = x,
                    yStart = yStart,
                    yEnd = yEnd,
                    glideMs = glideMs,
                    holdMs = holdMs,
                    screenWidthPx = screenW,
                    cancelled = cancelled
                )
                println(if (ok) "OK" else "CANCELLED")
                System.out.flush()
            }
        }
        readerThread.interrupt()
    }
}
