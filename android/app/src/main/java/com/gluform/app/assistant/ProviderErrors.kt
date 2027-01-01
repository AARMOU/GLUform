package com.gluform.app.assistant

import org.json.JSONObject

/** Turns a provider's error into something the owner can act on. The provider's own words
 * are shown on screen only. Diagnostics receive a label from a fixed list. */
internal object ProviderErrors {
    private val known = setOf("invalid_request_error","authentication_error","billing_error","permission_error",
        "not_found_error","conflict_error","request_too_large","rate_limit_error","api_error","timeout_error",
        "overloaded_error","insufficient_quota","invalid_api_key","model_not_found","rate_limit_exceeded",
        "server_error","enforced_spend_limit_reached")

    private fun detail(body: JSONObject?) = body?.optJSONObject("error")
    private fun codes(body: JSONObject?): List<String> {
        val error = detail(body) ?: return emptyList()
        return listOfNotNull(error.optJSONObject("details")?.opt("error_code") as? String,
            error.opt("code") as? String, error.opt("type") as? String)
    }

    fun label(body: JSONObject?) = codes(body).firstOrNull { it in known } ?: "other"

    /** Worth trying again without the owner. A spend limit or empty balance is not. */
    fun temporary(status: Int, body: JSONObject?): Boolean {
        val codes = codes(body)
        if (codes.any { it in setOf("enforced_spend_limit_reached","insufficient_quota","billing_error") }) return false
        return status in setOf(408,429,500,502,503,504,529) ||
            codes.any { it in setOf("overloaded_error","api_error","timeout_error","rate_limit_error","server_error","rate_limit_exceeded") }
    }

    /** One short line. Removes the key if a host echoes it, plus control characters. */
    fun quote(body: JSONObject?, secret: String): String {
        val raw = detail(body)?.opt("message") as? String ?: body?.opt("error") as? String ?: return ""
        val hidden = if (secret.length >= 6) raw.replace(secret,"[key]") else raw
        val clean = hidden.replace(Regex("""\b(sk|key)-[A-Za-z0-9_*.\-]{6,}"""),"[key]")
            .replace(Regex("""[\p{Cntrl}\p{Cf}\s]+""")," ").trim()
        return if (clean.length > 280) clean.take(279) + "…" else clean
    }

    fun explain(status: Int, body: JSONObject?, secret: String, retryAfter: String? = null): String {
        val codes = codes(body)
        val wait = retryAfter?.trim()?.toIntOrNull()?.takeIf { it in 1..86400 }
        val spent = codes.any { it in setOf("enforced_spend_limit_reached","insufficient_quota","billing_error") }
        val advice = when {
            status in 300..399 -> return "Redirect blocked. Enter the final HTTPS endpoint in Settings."
            spent || status == 402 -> "Billing or spend limit problem. Check credit and limits in your provider's console."
            status == 401 || "authentication_error" in codes || "invalid_api_key" in codes ->
                "The provider rejected the API key. Copy it again or create a new one."
            status == 403 || "permission_error" in codes -> "This key is not allowed to use that model or workspace."
            status == 404 || "not_found_error" in codes || "model_not_found" in codes ->
                "Model or endpoint not found. Check the model ID and full endpoint."
            status == 413 || "request_too_large" in codes -> "The request is too large. Start a new chat or remove images."
            status == 429 || "rate_limit_error" in codes ->
                if (wait != null) "Rate limit reached. Try again in $wait seconds." else "Rate or usage limit reached. Wait before trying again."
            status == 529 || "overloaded_error" in codes -> "The provider is overloaded. Try again shortly."
            status == 400 || status == 422 || "invalid_request_error" in codes -> "The provider refused the request."
            status >= 500 || codes.any { it in setOf("api_error","timeout_error","server_error") } ->
                "The provider had a temporary problem. Try again shortly."
            status == 0 -> "The provider stopped with an error. Nothing applied."
            else -> "Provider returned HTTP $status. Check the full endpoint and model."
        }
        val quote = quote(body,secret)
        return if (quote.isEmpty()) advice else "$advice\nProvider says: “$quote”"
    }
}
