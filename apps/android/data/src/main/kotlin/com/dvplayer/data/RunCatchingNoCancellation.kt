package com.dvplayer.data

import kotlinx.coroutines.CancellationException

/**
 * 不吞取消的 [runCatching]。契约（给评审和后人看）：
 *
 * - [CancellationException]（协程取消）**原样重抛**，不包进 [Result]：否则协程被取消时
 *   取消会被 runCatching 吞掉、当成一次「普通失败」，接着跑失败分支（写错误态 / 返回兜底值），
 *   而正确语义是让整个协程安静终止。
 * - 其余 [Throwable] 一律包进 [Result.failure]，与 [runCatching] 的行为一致。
 *
 * 包裹**挂起调用**（可能被取消）时用它替代 [runCatching]；纯同步代码（阻塞 JNI、解析、
 * close 等）不可能抛 [CancellationException]，继续用 [runCatching] 即可。
 */
inline fun <R> runCatchingNoCancellation(block: () -> R): Result<R> =
    try {
        Result.success(block())
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        Result.failure(throwable)
    }