package com.nuvio.tv.core.tmdb

import com.nuvio.tv.domain.model.ServerConfiguration
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException

internal class TmdbProxyInterceptor(
    private val server: ServerConfiguration,
    private val accessToken: () -> String?,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val token = accessToken()?.takeIf { it.isNotBlank() }
            ?: throw IOException("Sign in to use TMDB")
        val destination = server.backendUrl.toHttpUrlOrNull()?.takeIf { it.isHttps }
            ?.newBuilder()?.addPathSegments("functions/v1/tmdb-proxy")?.build()
            ?: throw IOException("TMDB requires an HTTPS backend")
        val source = chain.request().url
        val query = JSONObject()
        for (key in source.queryParameterNames) {
            query.put(key, source.queryParameter(key))
        }
        val payload = JSONObject()
            .put("path", source.pathSegments.joinToString("/"))
            .put("query", query)
        val request = Request.Builder()
            .url(destination)
            .header("Authorization", "Bearer $token")
            .header("apikey", server.publishableKey)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return chain.proceed(request)
    }
}
