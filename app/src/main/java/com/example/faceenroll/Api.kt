package com.example.faceenroll

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class Api(private val store: Store) {
    class Err(val code: Int, msg: String) : Exception(msg)

    /** TLS trust is limited to the single server certificate fingerprint received in the pairing QR. */
    private fun client(): OkHttpClient {
        val pin = store.pin ?: throw Err(0, "Not paired")
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>, a: String) = throw CertificateException()
            override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {
                val fp = MessageDigest.getInstance("SHA-256").digest(c[0].encoded).joinToString("") { "%02x".format(it) }
                if (!fp.equals(pin.replace(":", ""), true)) throw CertificateException("Server certificate does not match pairing")
            }
            override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, tm)
            .hostnameVerifier { _, _ -> true } // identity is established by the pinned certificate
            .callTimeout(60, TimeUnit.SECONDS).build()
    }

    fun call(method: String, path: String, body: RequestBody? = null, auth: Boolean = true, idem: String? = null): JSONObject {
        val rb = Request.Builder().url(store.baseUrl!!.trimEnd('/') + path)
            .method(method, body ?: if (method == "POST") "".toRequestBody() else null)
        if (auth) rb.header("Authorization", "Bearer ${store.credential}")
        idem?.let { rb.header("Idempotency-Key", it) }
        client().newCall(rb.build()).execute().use { r ->
            val j = runCatching { JSONObject(r.body?.string().orEmpty()) }.getOrDefault(JSONObject())
            // Rejected samples may come back as 422 with a status body; treat as a normal result.
            if (!r.isSuccessful && !(r.code == 422 && j.has("status")))
                throw Err(r.code, when (r.code) {
                    401, 403 -> "This device is not authorised. Re-pair with the server."
                    else -> j.optString("message", "Server error ${r.code}")
                })
            return j
        }
    }

    private fun json(vararg p: Pair<String, Any>) =
        JSONObject(mapOf(*p)).toString().toRequestBody("application/json".toMediaType())

    fun completePairing(token: String) = call("POST", "/v1/device-pairings/complete", json("token" to token), auth = false)
    fun createEnrollment(name: String, notice: String) =
        call("POST", "/v1/enrollments", json("display_name" to name, "notice_version" to notice, "authorized" to true))
    fun upload(id: String, file: File, key: String) = call("POST", "/v1/enrollments/$id/samples",
        MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "sample.jpg", file.asRequestBody("image/jpeg".toMediaType())).build(), idem = key)
    fun finalize(id: String) = call("POST", "/v1/enrollments/$id/finalize", idem = "fin-$id")
    fun status(id: String) = call("GET", "/v1/enrollments/$id")
    fun cancel(id: String) = call("DELETE", "/v1/enrollments/$id")
}
