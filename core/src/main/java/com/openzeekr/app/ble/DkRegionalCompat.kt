package com.openzeekr.app.ble

import com.openzeekr.app.config.ConfigStore
import com.openzeekr.app.net.ZeekrConst
import com.openzeekr.app.util.Logx
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

/**
 * Extended experimental [DkRegionalCompat] with a 14-vector `036708`
 * ("The current model is not configured with Bluetooth calibration information")
 * diagnostic and unlock cascade, preserved on a reference PR branch.
 *
 * Includes:
 *  1. Dynamic `baseUrl` routing (`EU` <-> `LA` / `SEA` / `ME`).
 *  2. Regional `key-list` `type = 2` -> `type = 1` fallback.
 *  3. Multi-vector `036708` recovery & diagnostics:
 *     - Raw `key-list` & `POST /sync-key-list` (`getDksOfCem`) `digitalKey` inspection
 *     - `repush-key-to-vechile` & `share-key` state-transition probes
 *     - `X-PROJECT-ID` (`ZEEKR_EU`, `ZEEKR_SEA`) & global `X-APP-ID` header overrides
 *     - `coefHash=0`, `other`, `iPhone17,2`, and `Pixel 8` query probes
 *     - `POST /key-info`, `GET /key-detail`, and `GET /pairing-code` (CCC 3.0 readiness)
 */
class DkRegionalCompat internal constructor(
    private val baseUrlProvider: () -> String,
    private val canSignKeyList: () -> Boolean,
    private val deviceIdProvider: () -> String,
    private val signProvider: () -> String,
    private val hasXchangerTokenProvider: () -> Boolean = { false },
) : Interceptor {

    constructor(store: ConfigStore, identity: DkIdentity) : this(
        baseUrlProvider = { store.current().baseUrl },
        canSignKeyList = {
            val cfg = store.current()
            cfg.userId.isNotBlank() && cfg.vin.isNotBlank()
        },
        deviceIdProvider = { identity.deviceId },
        signProvider = {
            val cfg = store.current()
            identity.signDkMessage(cfg.userId, cfg.vin)
        },
        hasXchangerTokenProvider = { store.current().xchangerToken.isNotBlank() },
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Volatile private var cachedKeyItem: JsonObject? = null
    @Volatile private var cachedKeyItemSummary: String = "none"

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = rewriteBaseUrl(chain.request())
        val path = req.url.encodedPath

        return when {
            path.endsWith("/digital-key-center/key-list") && req.method == "POST" ->
                handleKeyList(chain, req)
            path.endsWith("/digital-key-center/key-info") && req.method == "GET" ->
                handleKeyInfo(chain, req)
            else ->
                chain.proceed(req)
        }
    }

    private fun rewriteBaseUrl(req: Request): Request {
        val base = baseUrlProvider().trimEnd('/').toHttpUrlOrNull() ?: return req
        if (req.url.host.equals(base.host, ignoreCase = true) &&
            req.url.scheme.equals(base.scheme, ignoreCase = true) &&
            req.url.port == base.port
        ) {
            return req
        }
        val newUrl = req.url.newBuilder()
            .scheme(base.scheme)
            .host(base.host)
            .port(base.port)
            .build()
        return req.newBuilder().url(newUrl).build()
    }

    private fun handleKeyList(chain: Interceptor.Chain, req: Request): Response {
        val reqJson = readRequestJson(req)
        val reqType = (reqJson?.get("type") as? JsonPrimitive)?.intOrNull
        val dkType = (reqJson?.get("dkType") as? JsonPrimitive)?.intOrNull ?: 2

        val primary = chain.proceed(req)
        if (reqType == 1 || !canSignKeyList()) return primary

        val bodyStr = runCatching { primary.peekBody(256_000).string() }.getOrNull() ?: return primary
        val root = parseObj(bodyStr) ?: return primary
        val arr = root["data"] as? JsonArray
        if (root.str("code") != "000000" || !arr.isNullOrEmpty()) {
            arr?.let { inspectAndCacheKeyList(it, "type2") }
            return primary
        }

        val payload = buildJsonObject {
            put("deviceId", deviceIdProvider())
            put("dkType", dkType)
            put("signature", signProvider())
            put("type", 1)
        }.toString()
        val altReq = req.newBuilder()
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        val altResp = runCatching { chain.proceed(altReq) }.getOrNull() ?: return primary
        val altBody = runCatching { altResp.peekBody(256_000).string() }.getOrNull()
        val altRoot = parseObj(altBody)
        val altArr = altRoot?.get("data") as? JsonArray
        if (altRoot?.str("code") == "000000" && !altArr.isNullOrEmpty()) {
            Logx.d("provision", "DkRegionalCompat: key-list matched ${altArr.size} key(s) via type=1 fallback")
            inspectAndCacheKeyList(altArr, "dk$dkType/t1")
            primary.close()
            return altResp
        }
        altResp.close()
        return primary
    }

    private fun inspectAndCacheKeyList(arr: JsonArray, source: String) {
        val myDev = deviceIdProvider()
        val objs = arr.mapNotNull { it as? JsonObject }
        val picked = objs.firstOrNull { it.str("deviceId") == myDev } ?: objs.firstOrNull() ?: return
        cachedKeyItem = picked
        val nonEmptyKeys = picked.entries
            .filter { (_, v) -> v !is JsonNull && (v !is JsonPrimitive || v.content.isNotBlank()) }
            .map { it.key }
            .sorted()
        val st = picked.str("dkStatus") ?: "?"
        val hasBk = !picked.str("bookId").isNullOrBlank()
        cachedKeyItemSummary = "$source(st=$st,bk=${if (hasBk) "y" else "n"},keys=${nonEmptyKeys.joinToString("+")})"
    }

    private fun handleKeyInfo(chain: Interceptor.Chain, req: Request): Response {
        val origResp = chain.proceed(req)
        val origBody = runCatching { origResp.peekBody(256_000).string() }.getOrNull() ?: return origResp
        val origRoot = parseObj(origBody) ?: return origResp
        if (origRoot.str("code") != "036708") return origResp

        val dkId = req.url.queryParameter("dkId").orEmpty()
        if (dkId.isBlank() || !canSignKeyList()) return origResp

        val trace = ArrayList<String>(14)
        trace += "kl=$cachedKeyItemSummary"

        cachedKeyItem?.let { item ->
            extractMaterialFromObject(item, dkId)?.let { mat ->
                origResp.close()
                return syntheticKeyInfoOk(req, mat)
            }
        }

        val dkcBase = req.url.newBuilder().query(null).build().toString().substringBeforeLast("/key-info")

        for (t in listOf(1, 2)) {
            val syncPayload = buildJsonObject {
                put("deviceId", deviceIdProvider())
                put("dkType", 2)
                put("signature", signProvider())
                put("type", t)
            }.toString()
            val (code, root) = execSub(chain, Request.Builder().url("$dkcBase/sync-key-list").post(syncPayload.toRequestBody(JSON_MEDIA)).build())
            extractMaterialFromElement(root?.get("data"), dkId)?.let { mat ->
                origResp.close()
                return syntheticKeyInfoOk(req, mat)
            }
            trace += "sync$t=$code(${describeDataShape(root?.get("data"))})"
        }

        val bindPayload = buildJsonObject {
            put("deviceId", deviceIdProvider())
            put("dkId", dkId)
            put("signature", signProvider())
        }.toString()
        val (repushCode, repushRoot) = execSub(
            chain,
            Request.Builder().url("$dkcBase/repush-key-to-vechile").post(bindPayload.toRequestBody(JSON_MEDIA)).build(),
        )
        extractMaterialFromElement(repushRoot?.get("data"), dkId)?.let { mat ->
            origResp.close()
            return syntheticKeyInfoOk(req, mat)
        }
        trace += "repush=$repushCode"

        val (shareCode, shareRoot) = execSub(
            chain,
            Request.Builder().url("$dkcBase/share-key").post(bindPayload.toRequestBody(JSON_MEDIA)).build(),
        )
        extractMaterialFromElement(shareRoot?.get("data"), dkId)?.let { mat ->
            origResp.close()
            return syntheticKeyInfoOk(req, mat)
        }
        trace += "share=$shareCode"

        data class HeaderProbe(val name: String, val headers: Map<String, String>)
        val headerProbes = listOf(
            HeaderProbe("projEU", mapOf("X-PROJECT-ID" to "ZEEKR_EU")),
            HeaderProbe("projSEA", mapOf("X-PROJECT-ID" to "ZEEKR_SEA")),
            HeaderProbe(
                "globalAppId",
                mapOf(
                    "X-APP-ID" to ZeekrConst.XCHANGER_APP_ID_GLOBAL,
                    "AppId" to ZeekrConst.XCHANGER_APP_ID_GLOBAL,
                    "ACCEPT-LANGUAGE" to "pt-BR",
                ),
            ),
        )
        for (hp in headerProbes) {
            val u = keyInfoUrl(dkcBase, dkId, "google", "Pixel 7")
            val b = Request.Builder().url(u).get()
            hp.headers.forEach { (k, v) -> b.header(k, v) }
            val (code, root) = execSub(chain, b.build())
            extractMaterialFromElement(root?.get("data"), dkId)?.let { mat ->
                origResp.close()
                return syntheticKeyInfoOk(req, mat)
            }
            trace += "${hp.name}=$code"
        }

        data class QueryProbe(val name: String, val brand: String, val model: String, val extra: Map<String, String> = emptyMap())
        val queryProbes = listOf(
            QueryProbe("otherLc", "other", "other"),
            QueryProbe("coefHash0", "google", "Pixel 7", mapOf("coefHash" to "00000000000000000000000000000000")),
            QueryProbe("iOS16PM", "Apple", "iPhone17,2"),
            QueryProbe("Pixel8", "Google", "Pixel 8"),
        )
        for (qp in queryProbes) {
            val u = keyInfoUrl(dkcBase, dkId, qp.brand, qp.model, qp.extra)
            val (code, root) = execSub(chain, Request.Builder().url(u).get().build())
            extractMaterialFromElement(root?.get("data"), dkId)?.let { mat ->
                origResp.close()
                return syntheticKeyInfoOk(req, mat)
            }
            trace += "${qp.name}=$code"
        }

        val postKiBody = buildJsonObject {
            put("deviceId", deviceIdProvider())
            put("dkId", dkId)
            put("mobileBrand", "google")
            put("mobileModel", "Pixel 7")
            put("signature", signProvider())
        }.toString()
        val (postKiCode, postKiRoot) = execSub(
            chain,
            Request.Builder().url("$dkcBase/key-info").post(postKiBody.toRequestBody(JSON_MEDIA)).build(),
        )
        extractMaterialFromElement(postKiRoot?.get("data"), dkId)?.let { mat ->
            origResp.close()
            return syntheticKeyInfoOk(req, mat)
        }
        trace += "postKi=$postKiCode"

        val detailUrl = "$dkcBase/key-detail".toHttpUrlOrNull()!!.newBuilder()
            .addQueryParameter("deviceId", deviceIdProvider())
            .addQueryParameter("dkId", dkId)
            .addQueryParameter("signature", signProvider())
            .build()
        val (detailCode, detailRoot) = execSub(chain, Request.Builder().url(detailUrl).get().build())
        extractMaterialFromElement(detailRoot?.get("data"), dkId)?.let { mat ->
            origResp.close()
            return syntheticKeyInfoOk(req, mat)
        }
        trace += "detail=$detailCode"

        val (cccCode, cccRoot) = execSub(chain, Request.Builder().url("$dkcBase/pairing-code").get().build())
        val hasCccPwd = !(cccRoot?.get("data") as? JsonObject)?.str("phonePassword").isNullOrBlank()
        trace += "ccc=${if (hasCccPwd) "READY" else cccCode}"
        trace += "xcTok=${if (hasXchangerTokenProvider()) "yes" else "no"}"

        val origMsg = origRoot.str("msg") ?: "Bluetooth calibration missing"
        val enriched = buildJsonObject {
            put("code", "036708")
            put("msg", "$origMsg [${trace.joinToString("; ")}]")
        }.toString()
        origResp.close()
        return Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(enriched.toResponseBody(JSON_MEDIA))
            .build()
    }

    private fun keyInfoUrl(
        dkcBase: String,
        dkId: String,
        brand: String,
        model: String,
        extra: Map<String, String> = emptyMap(),
    ) = "$dkcBase/key-info".toHttpUrlOrNull()!!.newBuilder()
        .addQueryParameter("deviceId", deviceIdProvider())
        .addQueryParameter("dkId", dkId)
        .addQueryParameter("mobileBrand", brand)
        .addQueryParameter("mobileModel", model)
        .apply { extra.forEach { (k, v) -> addQueryParameter(k, v) } }
        .addQueryParameter("signature", signProvider())
        .build()

    private fun execSub(chain: Interceptor.Chain, req: Request): Pair<String, JsonObject?> {
        val resp = runCatching { chain.proceed(req) }.getOrElse { return "err" to null }
        return resp.use { r ->
            val txt = runCatching { r.body?.string() }.getOrNull()
            val obj = parseObj(txt)
            val code = obj?.str("code") ?: "HTTP${r.code}"
            code to obj
        }
    }

    private fun extractMaterialFromElement(el: JsonElement?, targetDkId: String): JsonObject? = when (el) {
        is JsonObject -> extractMaterialFromObject(el, targetDkId)
        is JsonArray -> {
            val objs = el.mapNotNull { it as? JsonObject }
            val matched = objs.firstOrNull { it.str("dkId") == targetDkId } ?: objs.firstOrNull()
            matched?.let { extractMaterialFromObject(it, targetDkId) }
        }
        else -> null
    }

    private fun extractMaterialFromObject(obj: JsonObject, targetDkId: String): JsonObject? {
        val digKey = listOf("digitalKey", "dkey", "bleKey", "keyContent", "keyData")
            .firstNotNullOfOrNull { k -> obj.str(k)?.takeIf { it.isNotBlank() } }
            ?: return null
        val bookId = obj.str("bookId") ?: cachedKeyItem?.str("bookId") ?: ""
        val cmac = obj.str("cmacKeyCert") ?: cachedKeyItem?.str("cmacKeyCert") ?: ""
        return buildJsonObject {
            put("dkId", obj.str("dkId") ?: targetDkId)
            put("bookId", bookId)
            put("digitalKey", digKey)
            put("cmacKeyCert", cmac)
            obj.str("coefSmallParam")?.let { put("coefSmallParam", it) }
            obj.str("coefBigParam")?.let { put("coefBigParam", it) }
            obj.str("mobileCode")?.let { put("mobileCode", it) }
        }
    }

    private fun syntheticKeyInfoOk(req: Request, dataObj: JsonObject): Response {
        val body = buildJsonObject {
            put("code", "000000")
            put("msg", "ok")
            put("data", dataObj)
        }.toString()
        return Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody(JSON_MEDIA))
            .build()
    }

    private fun describeDataShape(el: JsonElement?): String = when (el) {
        null, is JsonNull -> "null"
        is JsonObject -> el.keys.take(5).joinToString("+").ifBlank { "{}" }
        is JsonArray -> "arr[${el.size}]" + ((el.firstOrNull() as? JsonObject)?.keys?.take(5)?.joinToString("+")?.let { ":$it" } ?: "")
        is JsonPrimitive -> "prim(${el.content.length}B)"
    }

    private fun readRequestJson(req: Request): JsonObject? {
        val body = req.body ?: return null
        val raw = runCatching {
            Buffer().use { buf ->
                body.writeTo(buf)
                buf.readUtf8()
            }
        }.getOrNull()
        return parseObj(raw)
    }

    private fun parseObj(raw: String?): JsonObject? =
        raw?.takeIf { it.isNotBlank() }?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private companion object {
        val JSON_MEDIA = "application/json; charset=UTF-8".toMediaType()
    }
}
