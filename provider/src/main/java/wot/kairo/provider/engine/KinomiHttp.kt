package wot.kairo.provider.engine

import android.content.Context
import android.util.Log
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit

data class HttpResponseData(
    val status: Int,
    val body: String,
    val headers: Map<String, String>
)

object KinomiHttp {
    private const val TAG = "KinomiHttp"
    private const val DNS_PREF_KEY = "dns_pref"
    private const val HTTP_CACHE_SIZE_BYTES = 40L * 1024L * 1024L
    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var _baseClient: OkHttpClient = buildDefaultClient(null, 0)

    val baseClient: OkHttpClient
        get() = _baseClient

    @Synchronized
    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val dnsPref = readDnsPref(ctx)
        _baseClient = buildDefaultClient(ctx, dnsPref)
    }

    @Synchronized
    fun reinit(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val dnsPref = readDnsPref(ctx)
        _baseClient = buildDefaultClient(ctx, dnsPref)
    }

    private fun readDnsPref(context: Context): Int = runCatching {
        val prefs = context.getSharedPreferences("${context.packageName}_preferences", Context.MODE_PRIVATE)
        prefs.getInt(DNS_PREF_KEY, 0)
    }.getOrDefault(0)

    private fun buildDefaultClient(context: Context?, dnsPref: Int): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

        if (context != null) {
            runCatching {
                val cacheDir = File(context.cacheDir, "http_cache").apply { mkdirs() }
                builder.cache(Cache(cacheDir, HTTP_CACHE_SIZE_BYTES))
            }
        }

        val bootstrapClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        val doh = createDnsOverHttps(bootstrapClient, dnsPref)
        if (doh != null) {
            builder.dns(doh)
        }

        return builder.build()
    }

    private fun createDnsOverHttps(bootstrap: OkHttpClient, dnsPref: Int): DnsOverHttps? {
        val (url, ips) = when (dnsPref) {
            1 -> "https://dns.google/dns-query" to listOf("8.8.8.8", "8.8.4.4")
            2 -> "https://cloudflare-dns.com/dns-query" to listOf("1.1.1.1", "1.0.0.1")
            4 -> "https://dns.adguard.com/dns-query" to listOf("94.140.14.14", "94.140.15.15")
            5 -> "https://resolver2.dns.watch/dns-query" to listOf("84.200.69.80", "84.200.70.40")
            6 -> "https://dns.quad9.net/dns-query" to listOf("9.9.9.9", "149.112.112.112")
            7 -> "https://doh.dns.sb/dns-query" to listOf("185.222.222.222", "45.11.45.11")
            8 -> "https://private.canadianshield.cira.ca/dns-query" to listOf("149.112.121.10", "149.112.122.10")
            else -> return null
        }
        val httpUrl = url.toHttpUrlOrNull() ?: return null
        val bootstrapHosts = ips.mapNotNull { ip -> runCatching { InetAddress.getByName(ip) }.getOrNull() }
        return runCatching {
            DnsOverHttps.Builder()
                .client(bootstrap)
                .url(httpUrl)
                .bootstrapDnsHosts(bootstrapHosts)
                .build()
        }.getOrNull()
    }

    private fun clientWithTimeout(timeoutSec: Long): OkHttpClient {
        if (timeoutSec <= 0L) return _baseClient
        return _baseClient.newBuilder()
            .connectTimeout(timeoutSec, TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .writeTimeout(timeoutSec, TimeUnit.SECONDS)
            .build()
    }

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Long = 20L,
        cacheMinutes: Int = 0
    ): HttpResponseData {
        val reqBuilder = Request.Builder().url(url).get()
        if (!headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
            reqBuilder.header("User-Agent", DEFAULT_USER_AGENT)
        }
        headers.forEach { (k, v) ->
            if (k.isNotBlank()) reqBuilder.header(k, v)
        }
        if (cacheMinutes > 0) {
            reqBuilder.cacheControl(
                CacheControl.Builder().maxAge(cacheMinutes, TimeUnit.MINUTES).build()
            )
        }
        return clientWithTimeout(timeoutSec).newCall(reqBuilder.build()).execute().use { resp ->
            val hdrs = LinkedHashMap<String, String>()
            for (i in 0 until resp.headers.size) {
                hdrs[resp.headers.name(i)] = resp.headers.value(i)
            }
            HttpResponseData(
                status = resp.code,
                body = resp.body?.string().orEmpty(),
                headers = hdrs
            )
        }
    }

    fun post(
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String = "",
        timeoutSec: Long = 20L
    ): HttpResponseData {
        val contentType = headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value
            ?: "application/json; charset=utf-8"
        val reqBuilder = Request.Builder()
            .url(url)
            .post(body.toRequestBody(contentType.toMediaType()))
        if (!headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
            reqBuilder.header("User-Agent", DEFAULT_USER_AGENT)
        }
        headers.forEach { (k, v) ->
            if (k.isNotBlank() && !k.equals("Content-Type", ignoreCase = true)) {
                reqBuilder.header(k, v)
            }
        }
        return clientWithTimeout(timeoutSec).newCall(reqBuilder.build()).execute().use { resp ->
            val hdrs = LinkedHashMap<String, String>()
            for (i in 0 until resp.headers.size) {
                hdrs[resp.headers.name(i)] = resp.headers.value(i)
            }
            HttpResponseData(
                status = resp.code,
                body = resp.body?.string().orEmpty(),
                headers = hdrs
            )
        }
    }

    fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Long = 20L
    ): Pair<Int, ByteArray> {
        val reqBuilder = Request.Builder().url(url).get()
        if (!headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
            reqBuilder.header("User-Agent", DEFAULT_USER_AGENT)
        }
        headers.forEach { (k, v) -> if (k.isNotBlank()) reqBuilder.header(k, v) }
        return clientWithTimeout(timeoutSec).newCall(reqBuilder.build()).execute().use { resp ->
            resp.code to (resp.body?.bytes() ?: ByteArray(0))
        }
    }

    fun postBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray,
        contentType: String = "application/octet-stream",
        timeoutSec: Long = 20L
    ): Pair<Int, ByteArray> {
        val reqBuilder = Request.Builder()
            .url(url)
            .post(body.toRequestBody(contentType.toMediaType()))
        if (!headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
            reqBuilder.header("User-Agent", DEFAULT_USER_AGENT)
        }
        headers.forEach { (k, v) ->
            if (k.isNotBlank() && !k.equals("Content-Type", ignoreCase = true)) {
                reqBuilder.header(k, v)
            }
        }
        return clientWithTimeout(timeoutSec).newCall(reqBuilder.build()).execute().use { resp ->
            resp.code to (resp.body?.bytes() ?: ByteArray(0))
        }
    }

    fun cancelAll() {
        runCatching { _baseClient.dispatcher.cancelAll() }
    }

    fun getHttpCacheSizeBytes(context: Context): Long {
        val okhttpBytes = runCatching { _baseClient.cache?.size() ?: 0L }.getOrDefault(0L)
        if (okhttpBytes > 0L) return okhttpBytes
        val dir = File(context.applicationContext.cacheDir, "http_cache")
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun clearHttpCache(context: Context): Long {
        val before = getHttpCacheSizeBytes(context)
        runCatching { _baseClient.cache?.evictAll() }
        runCatching {
            val dir = File(context.applicationContext.cacheDir, "http_cache")
            if (dir.exists()) {
                dir.listFiles()?.forEach { child ->
                    if (child.name != "journal") child.deleteRecursively()
                }
            }
        }
        return before
    }

    fun removeCachedUrl(url: String) {
        val cache = _baseClient.cache ?: return
        runCatching {
            val it = cache.urls()
            while (it.hasNext()) {
                if (it.next() == url) {
                    it.remove()
                    break
                }
            }
        }
    }

    fun getImageCacheSizeBytes(context: Context): Long {
        val appCtx = context.applicationContext
        val dirs = listOf(
            File(appCtx.cacheDir, "image_cache"),
            File(appCtx.cacheDir, "coil3_disk_cache")
        )
        return dirs.filter { it.exists() }.sumOf { dir ->
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
    }

    fun clearImageCache(context: Context): Long {
        val before = getImageCacheSizeBytes(context)
        val appCtx = context.applicationContext
        listOf(
            File(appCtx.cacheDir, "image_cache"),
            File(appCtx.cacheDir, "coil3_disk_cache")
        ).forEach { dir ->
            runCatching { if (dir.exists()) dir.deleteRecursively() }
        }
        Log.d(TAG, "Cleared image cache: $before bytes")
        return before
    }
}
