package io.github.releasekite.core.internal

import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 在 [block] 执行期间监听协程取消；父协程取消/超时（`withTimeout`）时立即
 * `HttpURLConnection.disconnect()`，打断阻塞中的 `responseCode` / `inputStream.read()`。
 *
 * 监听协程跑在 [Dispatchers.Default] 而非调用方的 IO 线程，确保即使 IO 线程全部阻塞在
 * socket 读上也能执行断连；正常完成时在 finally 取消监听协程，不遗留后台任务。
 */
internal suspend fun <T> HttpURLConnection.withDisconnectOnCancel(
    block: suspend () -> T,
): T = coroutineScope {
    val connection = this@withDisconnectOnCancel
    // 只有「因取消而停止」才断连；正常完成或非取消异常后的收尾断连由调用方负责，
    // 否则在 responseCode 阶段返回后就会把连接断掉，后续读 body 失败。
    val completed = AtomicBoolean(false)
    val watcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!completed.get()) runCatching { connection.disconnect() }
        }
    }
    try {
        val result = block()
        completed.set(true)
        watcher.cancel()
        result
    } catch (t: Throwable) {
        if (currentCoroutineContext().isActive) completed.set(true)
        watcher.cancel()
        throw t
    }
}

/** 可取消的 responseCode 读取；取消时断开当前连接，打断阻塞的建连/读响应头。 */
internal suspend fun HttpURLConnection.responseCodeCancellable(): Int =
    withDisconnectOnCancel { responseCode }
