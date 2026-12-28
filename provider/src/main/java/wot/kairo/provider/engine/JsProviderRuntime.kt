package wot.kairo.provider.engine

import android.util.Base64
import android.util.Log
import androidx.annotation.Keep
import org.json.JSONObject
import org.mozilla.javascript.Context
import org.mozilla.javascript.Function
import org.mozilla.javascript.ScriptableObject

interface ProviderStorageStore {
    fun get(key: String): String
    fun set(key: String, value: String?)
    fun remove(key: String)
    fun clear()
}

@Keep
class JsStorageBridge(private val store: ProviderStorageStore? = null) {
    @Keep
    fun get(key: String?): String {
        if (key.isNullOrBlank()) return ""
        return runCatching { store?.get(key).orEmpty() }.getOrDefault("")
    }

    @Keep
    fun has(key: String?): Boolean = get(key).isNotBlank()

    @Keep
    fun set(key: String?, value: String?) {
        if (key.isNullOrBlank()) return
        runCatching { store?.set(key, value) }
    }

    @Keep
    fun remove(key: String?) {
        if (key.isNullOrBlank()) return
        runCatching { store?.remove(key) }
    }

    @Keep
    fun clear() {
        runCatching { store?.clear() }
    }
}

@Keep
class JsStreamEmitter(
    private val onEmit: (String) -> Unit,
    private val onSubs: (String) -> Unit
) {
    @Keep
    fun emit(streamJson: String?) {
        if (!streamJson.isNullOrBlank()) {
            onEmit(streamJson)
        }
    }

    @Keep
    fun emitSubs(subsJson: String?) {
        if (!subsJson.isNullOrBlank()) {
            onSubs(subsJson)
        }
    }
}

@Keep
class JsNetworkBridge {
    @Keep
    fun get(url: String): String = get(url, null)

    @Keep
    fun get(url: String, headersJson: String?): String {
        return runCatching {
            val hdrs = parseHeaders(headersJson)
            val resp = KinomiHttp.get(url, hdrs, timeoutSec = 20L)
            JSONObject().apply {
                put("status", resp.status)
                put("body", resp.body)
                put("headers", JSONObject(resp.headers))
            }.toString()
        }.getOrElse { err ->
            JSONObject().apply {
                put("status", 0)
                put("body", "")
                put("error", err.message ?: "Network GET error")
            }.toString()
        }
    }

    @Keep
    fun getBinaryBase64(url: String): String = getBinaryBase64(url, null)

    @Keep
    fun getBinaryBase64(url: String, headersJson: String?): String {
        return runCatching {
            val hdrs = parseHeaders(headersJson)
            val (status, bytes) = KinomiHttp.getBytes(url, hdrs, timeoutSec = 20L)
            JSONObject().apply {
                put("status", status)
                put("bodyBase64", Base64.encodeToString(bytes, Base64.NO_WRAP))
            }.toString()
        }.getOrElse { err ->
            JSONObject().apply {
                put("status", 0)
                put("bodyBase64", "")
                put("error", err.message ?: "Network GET bytes error")
            }.toString()
        }
    }

    @Keep
    fun post(url: String, headersJson: String?): String = post(url, headersJson, "")

    @Keep
    fun post(url: String, headersJson: String?, body: String?): String {
        return runCatching {
            val hdrs = parseHeaders(headersJson)
            val resp = KinomiHttp.post(url, hdrs, body.orEmpty(), timeoutSec = 20L)
            JSONObject().apply {
                put("status", resp.status)
                put("body", resp.body)
                put("headers", JSONObject(resp.headers))
            }.toString()
        }.getOrElse { err ->
            JSONObject().apply {
                put("status", 0)
                put("body", "")
                put("error", err.message ?: "Network POST error")
            }.toString()
        }
    }

    private fun parseHeaders(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val map = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k, "")
            if (k.isNotBlank() && v.isNotBlank()) {
                map[k] = v
            }
        }
        return map
    }
}

class JsProviderRuntime(
    val providerId: String,
    val displayName: String,
    val version: Int,
    val language: String,
    val iconUrl: String?,
    val description: String?,
    val tvTypes: List<String>,
    private val catalogJson: String,
    private val scripts: List<Pair<String, String>>,
    private val networkBridge: Any = JsNetworkBridge(),
    private val cryptoBridge: Any = JsCryptoBridge,
    private val storageBridge: Any = JsStorageBridge(),
    private val skipInitProbe: Boolean = false
) {
    private val scope: ScriptableObject
    private val handleRequestFn: Function
    val hasQuickSearch: Boolean
    val hasMainPage: Boolean
    val hasParallelStreams: Boolean

    init {
        val cx = Context.enter()
        try {
            cx.optimizationLevel = -1
            cx.languageVersion = Context.VERSION_ES6
            val globalScope = cx.initStandardObjects()
            ScriptableObject.putProperty(globalScope, "Network", Context.javaToJS(networkBridge, globalScope))
            ScriptableObject.putProperty(globalScope, "CryptoBridge", Context.javaToJS(cryptoBridge, globalScope))
            ScriptableObject.putProperty(globalScope, "Storage", Context.javaToJS(storageBridge, globalScope))
            val safeCatalog = if (catalogJson.trim().startsWith("{")) catalogJson.trim() else "{}"
            cx.evaluateString(globalScope, "var CATALOG_DATA = $safeCatalog;", "catalog.json", 1, null)
            for ((scriptName, scriptCode) in scripts) {
                cx.evaluateString(globalScope, scriptCode, scriptName, 1, null)
            }
            val fn = globalScope.get("handleRequest", globalScope) as? Function
                ?: throw IllegalStateException("Provider '$providerId' does not define handleRequest()")
            scope = globalScope
            handleRequestFn = fn
        } finally {
            Context.exit()
        }
        if (skipInitProbe) {
            hasQuickSearch = false
            hasParallelStreams = false
        } else {
            val apisInfo = runCatching { JSONObject(callRequest("apislist")) }.getOrNull()
            val apisObj = apisInfo?.optJSONObject("apis")
            hasQuickSearch = apisObj?.optBoolean("qsearch", false) == true
            hasParallelStreams = apisObj?.optBoolean("parallelStreams", false) == true
        }
        val catObj = runCatching { JSONObject(catalogJson) }.getOrNull()
        hasMainPage = (catObj?.length() ?: 0) > 0
    }

    /** Creates an isolated worker runtime sharing immutable scripts & bridges for true parallel execution. */
    fun createWorkerRuntime(): JsProviderRuntime = JsProviderRuntime(
        providerId = providerId,
        displayName = displayName,
        version = version,
        language = language,
        iconUrl = iconUrl,
        description = description,
        tvTypes = tvTypes,
        catalogJson = catalogJson,
        scripts = scripts,
        networkBridge = networkBridge,
        cryptoBridge = cryptoBridge,
        storageBridge = storageBridge,
        skipInitProbe = true
    )

    fun callRequest(requestType: String, params: Map<String, Any?> = emptyMap()): String {
        return callRequestWithEmitter(requestType, params, null)
    }

    fun callRequestWithEmitter(
        requestType: String,
        params: Map<String, Any?> = emptyMap(),
        emitter: JsStreamEmitter? = null
    ): String {
        val reqObj = JSONObject().apply {
            put("request_type", requestType)
            params.forEach { (k, v) ->
                if (v != null) put(k, v)
            }
        }
        val cx = Context.enter()
        return try {
            cx.optimizationLevel = -1
            cx.languageVersion = Context.VERSION_ES6
            if (emitter != null) {
                ScriptableObject.putProperty(scope, "StreamEmitter", Context.javaToJS(emitter, scope))
            } else {
                ScriptableObject.deleteProperty(scope, "StreamEmitter")
            }
            val result = handleRequestFn.call(cx, scope, scope, arrayOf(reqObj.toString()))
            Context.toString(result)
        } catch (t: Throwable) {
            Log.w("JsProviderRuntime", "[$providerId] handleRequest($requestType) failed: ${t.message}")
            "{}"
        } finally {
            if (emitter != null) {
                runCatching { ScriptableObject.deleteProperty(scope, "StreamEmitter") }
            }
            Context.exit()
        }
    }
}
