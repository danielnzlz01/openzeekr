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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * Modular, single-line OkHttp interceptor for [DkProvisioning] that keeps `DkProvisioning.kt`
 * conflict-free across upstream `borconi/openzeekr` rebases while adding:
 *
 *  1. Dynamic `baseUrl` routing (so switching regions EU <-> LA doesn't stay stuck on a lazy host).
 *  2. Regional `key-list` `type = 2` -> `type = 1` fallback (fixes `036902` + empty `key-list` on
 *     `LA`/`SEA` gateways).
 *  3. Multi-vector `036708` ("not configured with Bluetooth calibration information") recovery:
 *     checks raw `key-list`/`sync-key-list` (`getDksOfCem`) payloads, `repush`/`share-key` state
 *     transitions, `X-PROJECT-ID` & global `X-APP-ID` header partitions, `coefHash` & iOS/Pixel 8
 *     query variants, and alternate `key-detail`/`POST key-info`/`pairing-code` routes.
 */
class DkRegionalCompat(
    private val store: ConfigStore,
    private val identity: DkIdentity,
) : Interceptor {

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
        val base = store.current().baseUrl.trimEnd('/').toHttpUrlOrNull() ?: return req
        if (req.url.host.equals(base.host, ignoreCase = true) && req.url.scheme == base.scheme) {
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
        val primary = chain.proceed(req)
        val bodyStr = runCatching { primary.peekBody(256_000).string() }.getOrNull() ?: return primary
        val root = parseObj(bodyStr) ?: return primary
        val code = root.str("code")
        val arr = root["data"] as? JsonArray
        if (code != "000000" || !arr.isNullOrEmpty()) {
            arr?.let { inspectAndCacheKeyList(it, "type2") }
            return primary
        }

        val cfg = store.current()
        if (cfg.userId.isBlank() || cfg.vin.isBlank()) return primary

        // Primary type=2 returned empty [] -> try type=1 (used by LA/SEA com.zeekr.global).
        for ((dkType, listType) in listOf(2 to 1, 1 to 1)) {
            val payload = buildJsonObject {
                put("deviceId", identity.deviceId)
                put("dkType", dkType)
                put("signature", sign())
                put("type", listType)
            }.toString()
            val altReq = req.newBuilder()
                .post(payload.toRequestBody(JSON_MEDIA))
                .build()
            val altResp = runCatching { chain.proceed(altReq) }.getOrNull() ?: continue
            val altBody = runCatching { altResp.peekBody(256_000).string() }.getOrNull()
            val altRoot = parseObj(altBody)
            val altArr = altRoot?.get("data") as? JsonArray
            if (altRoot?.str("code") == "000000" && !altArr.isNullOrEmpty()) {
                Logx.d("provision", "DkRegionalCompat: key-list matched ${altArr.size} entry/entries via dkType=$dkType,type=$listType")
                inspectAndCacheKeyList(altArr, "dk$dkType/t$listType")
                primary.close()
                return altResp
            }
            altResp.close()
        }
        return primary
    }

    private fun inspectAndCacheKeyList(arr: JsonArray, source: String) {
        val myDev = identity.deviceId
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
        Logx.d("provision", "DkRegionalCompat cached key-list item: $cachedKeyItemSummary")
    }

    private fun handleKeyInfo(chain: Interceptor.Chain, req: Request): Response {
        val origResp = chain.proceed(req)
        val origBody = runCatching { origResp.peekBody(256_000).string() }.getOrNull() ?: return origResp
        val origRoot = parseObj(origBody) ?: return origResp
        if (origRoot.str("code") != "036708") return origResp

        val dkId = req.url.queryParameter("dkId").orEmpty()
        val cfg = store.current()
        if (dkId.isBlank() || cfg.userId.isBlank() || cfg.vin.isBlank()) return origResp

        val trace = ArrayList<String>(14)
        trace += "kl=$cachedKeyItemSummary"

        // 1. Check if key-list(type=1) itself already carried digitalKey!
        cachedKeyItem?.let { item ->
            extractMaterialFromObject(item, dkId)?.let { mat ->
                Logx.w("provision", "DkRegionalCompat: recovered digitalKey directly from key-list item!")
                origResp.close()
                return syntheticKeyInfoOk(req, mat)
            }
        }

        val dkcBase = req.url.newBuilder().query(null).build().toString().substringBeforeLast("/key-info")

        // 2. Creative Vector A: POST /sync-key-list (ZeekrBleClient.getDksOfCem - no mobileModel!)
        for (t in listOf(1, 2)) {
            val syncPayload = buildJsonObject {
                put("deviceId", identity.deviceId)
                put("dkType", 2)
                put("signature", sign())
                put("type", t)
            }.toString()
            val (code, root) = execSub(chain, Request.Builder().url("$dkcBase/sync-key-list").post(syncPayload.toRequestBody(JSON_MEDIA)).build())
            extractMaterialFromElement(root?.get("data"), dkId)?.let { mat ->
                Logx.w("provision", "DkRegionalCompat: recovered digitalKey via sync-key-list(type=$t)!")
                origResp.close()
                return syntheticKeyInfoOk(req, mat)
            }
            val shape = describeDataShape(root?.get("data"))
            trace += "sync$t=$code($shape)"
        }

        // 3. Creative Vector B: repush-key-to-vechile + share-key (owner skip-path check)
        val bindPayload = buildJsonObject {
            put("deviceId", identity.deviceId)
            put("dkId", dkId)
            put("signature", sign())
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

        // 4. Creative Vector C: Header-partition overrides on GET /key-info
        //    (HeaderInterceptor preserves headers already present on chain.request()!)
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
                Logx.w("provision", "DkRegionalCompat: recovered digitalKey via header override ${hp.name}!")
                origResp.close()
                return syntheticKeyInfoOk(req, mat)
            }
            trace += "${hp.name}=$code"
        }

        // 5. Creative Vector D: coefHash / iOS DK3.0 / exact-case Pixel 8 query probes on GET /key-info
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
                Logx.w("provision", "DkRegionalCompat: recovered digitalKey via query probe ${qp.name}!")
                origResp.close()
                return syntheticKeyInfoOk(req, mat)
            }
            trace += "${qp.name}=$code"
        }

        // 6. Creative Vector E: Alternate controller routes (POST /key-info, GET /key-detail, GET /pairing-code)
        val postKiBody = buildJsonObject {
            put("deviceId", identity.deviceId)
            put("dkId", dkId)
            put("mobileBrand", "google")
            put("mobileModel", "Pixel 7")
            put("signature", sign())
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
            .addQueryParameter("deviceId", identity.deviceId)
            .addQueryParameter("dkId", dkId)
            .addQueryParameter("signature", sign())
            .build()
        val (detailCode, detailRoot) = execSub(chain, Request.Builder().url(detailUrl).get().build())
        extractMaterialFromElement(detailRoot?.get("data"), dkId)?.let { mat ->
            origResp.close()
            return syntheticKeyInfoOk(req, mat)
        }
        trace += "detail=$detailCode"

        // Check if CCC / Apple-Wallet / Android-Wallet pairing-code works on this vehicle.
        val (cccCode, cccRoot) = execSub(chain, Request.Builder().url("$dkcBase/pairing-code").get().build())
        val hasCccPwd = !(cccRoot?.get("data") as? JsonObject)?.str("phonePassword").isNullOrBlank()
        trace += "ccc=${if (hasCccPwd) "READY" else cccCode}"
        trace += "xcTok=${if (cfg.xchangerToken.isNotBlank()) "yes" else "no"}"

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
        .addQueryParameter("deviceId", identity.deviceId)
        .addQueryParameter("dkId", dkId)
        .addQueryParameter("mobileBrand", brand)
        .addQueryParameter("mobileModel", model)
        .apply { extra.forEach { (k, v) -> addQueryParameter(k, v) } }
        .addQueryParameter("signature", sign())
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

    private fun sign(): String {
        val cfg = store.current()
        return identity.signDkMessage(cfg.userId, cfg.vin)
    }

    private fun parseObj(raw: String?): JsonObject? =
        raw?.takeIf { it.isNotBlank() }?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private companion object {
        val JSON_MEDIA = "application/json; charset=UTF-8".toMediaType()
    }
}
