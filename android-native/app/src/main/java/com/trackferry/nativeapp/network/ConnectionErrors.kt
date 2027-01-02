package com.trackferry.nativeapp.network

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** 只翻译连接错误。保留下载格式、存储等业务错误自己的说明。 */
internal fun Throwable.connectionHint(): String? = generateSequence(this) { it.cause }.firstNotNullOfOrNull { error ->
    when {
        error is IOException && error.message.orEmpty().contains("cleartext", ignoreCase = true) ->
            "系统拦截了 HTTP，请改用 HTTPS 地址"
        error is ServerResponseError -> error.message
        error is SSLException -> "HTTPS 连接失败，请检查证书和域名"
        error is UnknownHostException -> "找不到域名，请检查拼写和 DNS"
        error is SocketTimeoutException || error is java.io.InterruptedIOException && error.message == "timeout" ->
            "连接超时，请检查网络后重试"
        error is ConnectException || error is NoRouteToHostException -> "连不上服务端，请检查地址、端口和网络"
        error is java.net.SocketException -> "连接中断，请检查网络后重试"
        else -> null
    }
}

internal fun connectErrorText(error: Throwable) =
    error.connectionHint() ?: "连不上服务端，请检查网络、地址和端口"

internal class ServerResponseError(status: Int) : IOException(serviceError(status))

internal fun serviceError(status: Int) = when (status) {
    401, 403 -> "访问受阻，请检查反代或 Wi-Fi 登录（HTTP $status）"
    else -> "服务端暂不可用，请检查 NAS 和反代（HTTP $status）"
}
