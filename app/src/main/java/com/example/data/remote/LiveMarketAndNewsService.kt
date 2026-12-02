package com.example.data.remote

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.example.BuildConfig
import com.example.data.local.UserPreferencesManager
import com.example.model.BrokerContractSpec
import com.example.model.MacroNewsArticle
import com.example.model.MacroSentiment
import com.example.model.MarketSymbol
import com.example.model.Mt5RateBar
import com.example.model.NewsImpactLevel
import com.example.model.OnlineDataProvider
import com.example.model.Timeframe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class LiveMarketAndNewsService(
    private val preferencesManager: UserPreferencesManager? = null
) {

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    sealed class RatesFetchOutcome {
        data class Success(
            val bars: List<Mt5RateBar>,
            val provider: OnlineDataProvider,
            val endpointUrl: String,
            val httpStatusCode: Int,
            val serverFetchTimestampMs: Long,
            val latestBarTimestampSec: Long,
            val brokerContractSpec: BrokerContractSpec? = null
        ) : RatesFetchOutcome()

        data class Error(
            val provider: OnlineDataProvider,
            val endpointUrl: String,
            val httpStatusCode: Int,
            val errorMessage: String,
            val failedAtMs: Long
        ) : RatesFetchOutcome()
    }

    sealed class NewsFetchOutcome {
        data class Success(
            val articles: List<MacroNewsArticle>,
            val endpointUrl: String,
            val httpStatusCode: Int,
            val fetchedAtMs: Long
        ) : NewsFetchOutcome()

        data class Error(
            val endpointUrl: String,
            val httpStatusCode: Int,
            val errorMessage: String
        ) : NewsFetchOutcome()
    }

    /**
     * Mengambil data OHLCV asli secara online dari provider yang dipilih.
     * Urutan diselaraskan 100% dengan standar ArraySetAsSeries(true) di MetaTrader 5:
     * - barIndex = 0 : Candle sedang berjalan (Forming Bar di ujung PALING KANAN grafik MT5)
     * - barIndex = 1 : Candle terakhir yang SUDAH TUTUP (di sebelah kiri Candle [0])
     * - barIndex = 2..N : Candle historis yang sudah tutup (semakin besar indeks = semakin ke KIRI di grafik MT5)
     */
    suspend fun fetchSymbolRates(
        symbol: MarketSymbol,
        timeframe: Timeframe,
        provider: OnlineDataProvider
    ): RatesFetchOutcome = withContext(Dispatchers.IO) {
        val fetchTimeMs = System.currentTimeMillis()
        if (provider == OnlineDataProvider.ELEV8_METAAPI) {
            return@withContext fetchElev8MetaApiRates(symbol, timeframe, fetchTimeMs)
        }

        val url = buildProviderUrl(symbol, timeframe, provider)

        try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; HUB-SmartPatternEnginePro/1.0)")
                .header("Accept", "application/json")
                .build()

            okHttpClient.newCall(request).execute().use { response ->
                val code = response.code
                val bodyStr = response.body?.string().orEmpty()

                if (!response.isSuccessful || bodyStr.isBlank()) {
                    return@withContext RatesFetchOutcome.Error(
                        provider = provider,
                        endpointUrl = url,
                        httpStatusCode = code,
                        errorMessage = "HTTP $code dari ${provider.shortLabel}: Server menolak atau respons kosong.",
                        failedAtMs = fetchTimeMs
                    )
                }

                val parsedBars = when (provider) {
                    OnlineDataProvider.ELEV8_METAAPI -> emptyList()
                    OnlineDataProvider.BINANCE_VISION -> parseBinanceKlines(bodyStr, symbol, timeframe)
                    OnlineDataProvider.YAHOO_FINANCE -> parseYahooChartJson(bodyStr, symbol, timeframe)
                    OnlineDataProvider.KRAKEN_SPOT -> parseKrakenOhlcJson(bodyStr, symbol, timeframe)
                    OnlineDataProvider.BITFINEX_PUBLIC -> parseBitfinexCandlesJson(bodyStr, symbol, timeframe)
                    OnlineDataProvider.OKX_GLOBAL -> parseOkxCandlesJson(bodyStr, symbol, timeframe)
                    OnlineDataProvider.KUCOIN_SPOT -> parseKucoinCandlesJson(bodyStr, symbol, timeframe)
                    OnlineDataProvider.OFFLINE_SIMULATION_TEST -> emptyList()
                }

                if (parsedBars.size < 30) {
                    return@withContext RatesFetchOutcome.Error(
                        provider = provider,
                        endpointUrl = url,
                        httpStatusCode = code,
                        errorMessage = "Data dari ${provider.shortLabel} hanya berisi ${parsedBars.size} candle (minimal 30 candle diperlukan).",
                        failedAtMs = fetchTimeMs
                    )
                }

                return@withContext RatesFetchOutcome.Success(
                    bars = parsedBars,
                    provider = provider,
                    endpointUrl = url,
                    httpStatusCode = code,
                    serverFetchTimestampMs = fetchTimeMs,
                    latestBarTimestampSec = parsedBars.first().timeEpochSec
                )
            }
        } catch (e: Exception) {
            return@withContext RatesFetchOutcome.Error(
                provider = provider,
                endpointUrl = url,
                httpStatusCode = 0,
                errorMessage = "${e.javaClass.simpleName}: ${e.localizedMessage ?: "Tidak dapat menjangkau server ${provider.baseHost}"}",
                failedAtMs = fetchTimeMs
            )
        }
    }

    fun buildProviderUrl(
        symbol: MarketSymbol,
        timeframe: Timeframe,
        provider: OnlineDataProvider
    ): String {
        return when (provider) {
            OnlineDataProvider.ELEV8_METAAPI -> {
                val region = discoveredMetaApiRegion ?: getMetaApiRegion()
                val maskedAcc = maskCredentialId(getMetaApiAccountId()).ifEmpty { "ACCOUNT_ID" }
                val symWithSuffix = discoveredElev8Symbol[symbol] ?: getElev8SymbolWithSuffix(symbol)
                "https://mt-market-data-client-api-v1.$region.agiliumtrade.ai/users/current/accounts/$maskedAcc/historical-market-data/symbols/$symWithSuffix/timeframes/${timeframe.binanceInterval}/candles?limit=500"
            }
            OnlineDataProvider.BINANCE_VISION -> {
                val ticker = if (symbol == MarketSymbol.XAUUSD) "PAXGUSDT" else "EURUSDT"
                // Ambil 500 candle agar pemanasan EMA 200, RSI 14, MACD, dan ADX 14 akurat seperti MT5 Web
                "https://data-api.binance.vision/api/v3/klines?symbol=$ticker&interval=${timeframe.binanceInterval}&limit=500"
            }
            OnlineDataProvider.YAHOO_FINANCE -> {
                val ticker = if (symbol == MarketSymbol.XAUUSD) "GC=F" else "EURUSD=X"
                "https://query1.finance.yahoo.com/v8/finance/chart/$ticker?interval=${timeframe.yahooInterval}&range=${timeframe.yahooRange}"
            }
            OnlineDataProvider.KRAKEN_SPOT -> {
                val pair = if (symbol == MarketSymbol.XAUUSD) "PAXGUSD" else "EURUSD"
                "https://api.kraken.com/0/public/OHLC?pair=$pair&interval=${timeframe.krakenInterval}"
            }
            OnlineDataProvider.BITFINEX_PUBLIC -> {
                val pair = if (symbol == MarketSymbol.XAUUSD) "tXAUT:UST" else "tEURUST"
                "https://api-pub.bitfinex.com/v2/candles/trade:${timeframe.binanceInterval}:$pair/hist?limit=500"
            }
            OnlineDataProvider.OKX_GLOBAL -> {
                val instId = if (symbol == MarketSymbol.XAUUSD) "PAXG-USDT" else "USDT-EUR"
                val okxBar = if (timeframe == Timeframe.H1) "1H" else timeframe.binanceInterval
                "https://www.okx.com/api/v5/market/candles?instId=$instId&bar=$okxBar&limit=300"
            }
            OnlineDataProvider.KUCOIN_SPOT -> {
                val pair = if (symbol == MarketSymbol.XAUUSD) "PAXG-USDT" else "USDT-EUR"
                val kcType = when (timeframe) {
                    Timeframe.M1 -> "1min"
                    Timeframe.M5 -> "5min"
                    Timeframe.M15 -> "15min"
                    Timeframe.M30 -> "30min"
                    Timeframe.H1 -> "1hour"
                }
                "https://api.kucoin.com/api/v1/market/candles?type=$kcType&symbol=$pair"
            }
            OnlineDataProvider.OFFLINE_SIMULATION_TEST -> {
                "https://offline-provider.invalid/api/v1/ohlc?symbol=${symbol.code}&tf=${timeframe.label}"
            }
        }
    }

    // Pembatas request paralel MetaApi (maksimal 3 bersamaan agar tidak melanggar batas 5 request paralel MetaApi)
    private val metaApiSemaphore = Semaphore(3)

    @Volatile
    private var discoveredMetaApiRegion: String? = null

    private val discoveredElev8Symbol = java.util.concurrent.ConcurrentHashMap<MarketSymbol, String>()
    private val discoveredContractSpecs = java.util.concurrent.ConcurrentHashMap<String, BrokerContractSpec>()
    private val discoveredAccountCurrency = java.util.concurrent.ConcurrentHashMap<String, String>()

    @Volatile
    private var customMetaApiAccountId: String? = null

    @Volatile
    private var customMetaApiAuthToken: String? = null

    @Volatile
    private var customMetaApiRegion: String? = null

    init {
        preferencesManager?.let { prefs ->
            val savedAcc = prefs.getMetaApiAccountId()
            val savedTok = prefs.getMetaApiAuthToken()
            val savedReg = prefs.getMetaApiRegion()
            if (savedAcc.isNotBlank()) customMetaApiAccountId = savedAcc
            if (savedTok.isNotBlank()) customMetaApiAuthToken = savedTok
            if (!savedReg.isNullOrBlank()) {
                customMetaApiRegion = savedReg
                discoveredMetaApiRegion = savedReg
            }
        }
    }

    fun setCustomMetaApiCredentials(accountId: String, authToken: String, region: String? = null) {
        val cleanAcc = accountId.trim()
        val cleanTok = authToken.trim()
        val cleanReg = region?.trim()
        customMetaApiAccountId = cleanAcc
        customMetaApiAuthToken = cleanTok
        if (!cleanReg.isNullOrBlank()) {
            customMetaApiRegion = cleanReg
            discoveredMetaApiRegion = cleanReg
        }
        discoveredContractSpecs.clear()
        discoveredAccountCurrency.clear()
        preferencesManager?.saveMetaApiCredentials(cleanAcc, cleanTok, cleanReg)
    }

    fun clearCustomMetaApiCredentials() {
        customMetaApiAccountId = null
        customMetaApiAuthToken = null
        customMetaApiRegion = null
        discoveredMetaApiRegion = null
        discoveredElev8Symbol.clear()
        discoveredContractSpecs.clear()
        discoveredAccountCurrency.clear()
        preferencesManager?.clearMetaApiCredentials()
    }

    fun hasCustomCredentials(): Boolean {
        return preferencesManager?.hasCustomCredentials() == true ||
            (!customMetaApiAccountId.isNullOrBlank() && !customMetaApiAuthToken.isNullOrBlank())
    }

    fun getMetaApiAccountId(): String {
        return customMetaApiAccountId?.trim().orEmpty()
    }

    fun getMetaApiAuthToken(): String {
        return customMetaApiAuthToken?.trim().orEmpty()
    }

    fun getMetaApiRegion(): String {
        customMetaApiRegion?.let { if (it.isNotBlank()) return it }
        return discoveredMetaApiRegion ?: "new-york"
    }

    private fun getElev8SymbolWithSuffix(symbol: MarketSymbol): String {
        return discoveredElev8Symbol[symbol] ?: symbol.code
    }

    fun isMetaApiConfigured(): Boolean {
        val accId = getMetaApiAccountId()
        val token = getMetaApiAuthToken()
        return isValidMetaApiAccountId(accId) &&
            accId != "YOUR_METAAPI_ACCOUNT_ID" &&
            token.isNotEmpty() &&
            token != "YOUR_METAAPI_AUTH_TOKEN"
    }

    /**
     * Mendeteksi otomatis region akun MetaApi dari Provisioning API
     * dan mendeteksi nama simbol persis pada broker MT5 Elev8 (XAUUSD, XAUUSD.sml, XAUUSDm, dll.)
     */
    private fun discoverMetaApiRegionIfNeeded(accountId: String, authToken: String): String? {
        discoveredMetaApiRegion?.let { return it }
        val provHosts = listOf(
            "https://mt-provisioning-api-v1.agiliumtrade.agiliumtrade.ai",
            "https://mt-provisioning-api-v1.agiliumtrade.ai",
            "https://mt-provisioning-api-v1.new-york.agiliumtrade.ai",
            "https://mt-provisioning-api-v1.london.agiliumtrade.ai",
            "https://mt-provisioning-api-v1.singapore.agiliumtrade.ai"
        )
        for (host in provHosts) {
            val res = runCatching {
                val provUrl = "$host/users/current/accounts/$accountId"
                val req = Request.Builder()
                    .url(provUrl)
                    .header("auth-token", authToken)
                    .header("Accept", "application/json")
                    .build()
                okHttpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        if (body.isNotBlank()) {
                            val json = JSONObject(body)
                            val region = json.optString("region", "").trim()
                            if (region.isNotEmpty()) {
                                discoveredMetaApiRegion = region
                                return@runCatching region
                            }
                        }
                    }
                    null
                }
            }.getOrNull()
            if (!res.isNullOrBlank()) return res
        }
        return null
    }

    private fun discoverBrokerSymbolIfNeeded(
        region: String,
        accountId: String,
        authToken: String,
        symbol: MarketSymbol
    ): String? {
        discoveredElev8Symbol[symbol]?.let { return it }
        val symHosts = listOf(
            "https://mt-client-api-v1.$region.agiliumtrade.ai",
            "https://mt-client-api-v1.$region.agiliumtrade.agiliumtrade.ai"
        )
        for (host in symHosts) {
            val res = runCatching {
                val symUrl = "$host/users/current/accounts/$accountId/symbols"
                val req = Request.Builder()
                    .url(symUrl)
                    .header("auth-token", authToken)
                    .header("Accept", "application/json")
                    .build()
                okHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) return@use null
                    val arr = JSONArray(body)
                    val allSymbols = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val item = arr.optString(i, "").trim()
                        if (item.isNotEmpty()) {
                            allSymbols.add(item)
                        } else {
                            val objSym = arr.optJSONObject(i)?.optString("symbol", "")?.trim().orEmpty()
                            if (objSym.isNotEmpty()) allSymbols.add(objSym)
                        }
                    }
                    val configured = getElev8SymbolWithSuffix(symbol)
                    val match = allSymbols.firstOrNull { it.equals(configured, ignoreCase = true) }
                        ?: allSymbols.firstOrNull { it.equals(symbol.code, ignoreCase = true) }
                        ?: allSymbols.firstOrNull { it.equals("${symbol.code}.sml", ignoreCase = true) }
                        ?: allSymbols.firstOrNull { it.startsWith(symbol.code, ignoreCase = true) }
                    if (!match.isNullOrEmpty()) {
                        discoveredElev8Symbol[symbol] = match
                    }
                    match
                }
            }.getOrNull()
            if (!res.isNullOrBlank()) return res
        }
        return null
    }

    private fun fetchBrokerContractSpecIfNeeded(
        clientDomain: String,
        region: String,
        accountId: String,
        authToken: String,
        encodedSym: String,
        rawSym: String,
        symbol: MarketSymbol
    ): BrokerContractSpec? {
        val cacheKey = "${accountId.hashCode()}:${symbol.code}:$rawSym"
        discoveredContractSpecs[cacheKey]?.let { return it }

        val accountCurrency = discoveredAccountCurrency[accountId.hashCode().toString()] ?: runCatching {
            val accReq = Request.Builder()
                .url("$clientDomain/users/current/accounts/$accountId/account-information")
                .header("auth-token", authToken)
                .header("Accept", "application/json")
                .build()
            okHttpClient.newCall(accReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    if (body.isNotBlank()) {
                        JSONObject(body).optString("currency", "USD").trim().ifEmpty { "USD" }
                    } else "USD"
                } else "USD"
            }
        }.getOrDefault("USD").also {
            discoveredAccountCurrency[accountId.hashCode().toString()] = it
        }

        val spec = runCatching {
            val specUrl = "$clientDomain/users/current/accounts/$accountId/symbols/$encodedSym/specification"
            val specReq = Request.Builder()
                .url(specUrl)
                .header("auth-token", authToken)
                .header("Accept", "application/json")
                .build()
            okHttpClient.newCall(specReq).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return@use null
                val json = JSONObject(body)
                val contractSize = json.optDouble("contractSize", -1.0)
                val tickSize = json.optDouble("tickSize", -1.0)
                val tickValue = json.optDouble("tickValue", -1.0)
                val minVol = json.optDouble("minVolume", 0.01).takeIf { it > 0.0 } ?: 0.01
                val maxVol = json.optDouble("maxVolume", 100.0).takeIf { it > 0.0 } ?: 100.0
                val volStep = json.optDouble("volumeStep", 0.01).takeIf { it > 0.0 } ?: 0.01

                if (contractSize > 0.0 && tickSize > 0.0 && tickValue > 0.0) {
                    BrokerContractSpec(
                        brokerSymbol = rawSym,
                        accountCurrency = accountCurrency,
                        contractSize = contractSize,
                        tickSize = tickSize,
                        tickValue = tickValue,
                        minVolume = minVol,
                        maxVolume = maxVol,
                        volumeStep = volStep,
                        isBrokerVerified = true
                    )
                } else {
                    null
                }
            }
        }.getOrNull()

        if (spec != null) {
            discoveredContractSpecs[cacheKey] = spec
        }
        return spec
    }

    /**
     * Konektor Resmi Elev8 MT5 Cloud via MetaApi:
     * - Historical Candles: mt-market-data-client-api-v1.<region>.agiliumtrade.ai (dan fallback agiliumtrade.agiliumtrade.ai)
     * - Current Candle [0] & Symbols: mt-client-api-v1.<region>.agiliumtrade.ai (dan fallback agiliumtrade.agiliumtrade.ai)
     * - Jika kredensial belum diisi atau masa uji coba habis (HTTP 401/402/403/404/429),
     *   mengembalikan status OFFLINE secara jujur tanpa membocorkan token/accountId mentah.
     */
    private suspend fun fetchElev8MetaApiRates(
        symbol: MarketSymbol,
        timeframe: Timeframe,
        fetchTimeMs: Long
    ): RatesFetchOutcome = metaApiSemaphore.withPermit {
        val defaultUrl = buildProviderUrl(symbol, timeframe, OnlineDataProvider.ELEV8_METAAPI)
        if (!isMetaApiConfigured()) {
            return@withPermit RatesFetchOutcome.Error(
                provider = OnlineDataProvider.ELEV8_METAAPI,
                endpointUrl = defaultUrl,
                httpStatusCode = 401,
                errorMessage = "OFFLINE — Kredensial Elev8 MT5 (MetaApi) belum diisi. Anda dapat memasukkan Account ID & Token langsung di tombol 'Konfigurasi Akun Elev8' di bawah ini.",
                failedAtMs = fetchTimeMs
            )
        }

        val accountId = getMetaApiAccountId()
        val authToken = getMetaApiAuthToken()
        if (!isValidMetaApiAccountId(accountId)) {
            return@withPermit RatesFetchOutcome.Error(
                provider = OnlineDataProvider.ELEV8_METAAPI,
                endpointUrl = defaultUrl,
                httpStatusCode = 400,
                errorMessage = "Format Account ID MetaApi tidak valid. Pastikan hanya berisi huruf, angka, tanda hubung (-), atau titik.",
                failedAtMs = fetchTimeMs
            )
        }
        val autoRegion = discoverMetaApiRegionIfNeeded(accountId, authToken)
        val regionsToTry = listOfNotNull(autoRegion, getMetaApiRegion(), "new-york", "london", "singapore", "vint-hill").distinct()
        val tfParam = timeframe.binanceInterval

        var lastHttpCode = 0
        var lastErrorMsg = ""
        var lastUrl = defaultUrl

        for (region in regionsToTry) {
            val autoSym = discoverBrokerSymbolIfNeeded(region, accountId, authToken, symbol)
            val symbolCandidates = listOfNotNull(
                autoSym,
                getElev8SymbolWithSuffix(symbol),
                symbol.code,
                "${symbol.code}.sml",
                "${symbol.code}m"
            ).distinct()

            for (rawSym in symbolCandidates) {
                val encodedSym = URLEncoder.encode(rawSym, "UTF-8").replace("+", "%20")
                val domainCandidates = listOf(
                    "https://mt-market-data-client-api-v1.$region.agiliumtrade.ai" to "https://mt-client-api-v1.$region.agiliumtrade.ai",
                    "https://mt-market-data-client-api-v1.$region.agiliumtrade.agiliumtrade.ai" to "https://mt-client-api-v1.$region.agiliumtrade.agiliumtrade.ai"
                )

                for ((marketDataDomain, clientDomain) in domainCandidates) {
                    val histUrl = "$marketDataDomain/users/current/accounts/$accountId/historical-market-data/symbols/$encodedSym/timeframes/$tfParam/candles?limit=500"
                    val currentUrl = "$clientDomain/users/current/accounts/$accountId/symbols/$encodedSym/current-candles/$tfParam?keepSubscription=true"
                    val redactedHistUrl = redactSensitiveUrl(histUrl, accountId)
                    lastUrl = redactedHistUrl

                    try {
                        val histReq = Request.Builder()
                            .url(histUrl)
                            .header("auth-token", authToken)
                            .header("Accept", "application/json")
                            .build()

                        okHttpClient.newCall(histReq).execute().use { response ->
                            val code = response.code
                            val bodyStr = response.body?.string().orEmpty()
                            lastHttpCode = code

                            if (code in 200..299 && bodyStr.isNotBlank()) {
                                discoveredMetaApiRegion = region
                                discoveredElev8Symbol[symbol] = rawSym

                                val currentCandleJson = runCatching {
                                    val curReq = Request.Builder()
                                        .url(currentUrl)
                                        .header("auth-token", authToken)
                                        .header("Accept", "application/json")
                                        .build()
                                    okHttpClient.newCall(curReq).execute().use { curResp ->
                                        if (curResp.isSuccessful) curResp.body?.string() else null
                                    }
                                }.getOrNull()

                                val parsedBars = parseMetaApiCandlesJson(bodyStr, currentCandleJson, symbol, timeframe)
                                if (parsedBars.size >= 30) {
                                    val contractSpec = fetchBrokerContractSpecIfNeeded(
                                        clientDomain = clientDomain,
                                        region = region,
                                        accountId = accountId,
                                        authToken = authToken,
                                        encodedSym = encodedSym,
                                        rawSym = rawSym,
                                        symbol = symbol
                                    )
                                    return@withPermit RatesFetchOutcome.Success(
                                        bars = parsedBars,
                                        provider = OnlineDataProvider.ELEV8_METAAPI,
                                        endpointUrl = redactedHistUrl,
                                        httpStatusCode = code,
                                        serverFetchTimestampMs = fetchTimeMs,
                                        latestBarTimestampSec = parsedBars.first().timeEpochSec,
                                        brokerContractSpec = contractSpec
                                    )
                                } else {
                                    lastErrorMsg = "Server MT5 Elev8 ($region) hanya mengembalikan ${parsedBars.size} candle untuk $rawSym."
                                }
                            } else {
                                val snippet = sanitizeSensitiveText(bodyStr.take(180), accountId, authToken)
                                lastErrorMsg = when (code) {
                                    401 -> "OFFLINE (HTTP 401) — Token MetaApi tidak valid atau kedaluwarsa. Periksa token di akun app.metaapi.cloud."
                                    402, 403, 429 -> "OFFLINE (HTTP $code) — Kuota Gratis 17 Hari / Kredit CPU MetaApi Habis. Silakan Top-Up saldo di https://app.metaapi.cloud atau beralih ke Server Publik Gratis."
                                    404 -> "OFFLINE (HTTP 404) — Akun MT5 Elev8 berstatus UNDEPLOYED di app.metaapi.cloud atau simbol '$rawSym' tidak ditemukan. Pastikan akun berstatus DEPLOYED & CONNECTED."
                                    else -> "OFFLINE (HTTP $code) dari Elev8 MT5 ($region): $snippet"
                                }
                                if (code == 401 || code == 402 || code == 429) {
                                    break
                                }
                            }
                        }
                    } catch (e: Exception) {
                        val safeErr = sanitizeSensitiveText(
                            e.localizedMessage ?: "Gagal menghubungi server MetaApi ($region)",
                            accountId,
                            authToken
                        )
                        lastErrorMsg = "${e.javaClass.simpleName}: $safeErr"
                    }
                    if (lastHttpCode == 401 || lastHttpCode == 402 || lastHttpCode == 429) {
                        break
                    }
                }
                if (lastHttpCode == 401 || lastHttpCode == 402 || lastHttpCode == 429) {
                    break
                }
            }
            if (lastHttpCode == 401 || lastHttpCode == 402 || lastHttpCode == 429) {
                break
            }
        }

        return@withPermit RatesFetchOutcome.Error(
            provider = OnlineDataProvider.ELEV8_METAAPI,
            endpointUrl = lastUrl,
            httpStatusCode = lastHttpCode,
            errorMessage = lastErrorMsg.ifEmpty {
                "OFFLINE — Tidak dapat menjangkau server Elev8 MT5 (MetaApi). Periksa status DEPLOYED atau beralih ke Server Publik Gratis."
            },
            failedAtMs = fetchTimeMs
        )
    }

    private fun parseMetaApiCandlesJson(
        historicalJsonStr: String,
        currentCandleJsonStr: String?,
        symbol: MarketSymbol,
        timeframe: Timeframe
    ): List<Mt5RateBar> {
        val rawChronological = mutableListOf<Mt5RateBar>()
        val array = JSONArray(historicalJsonStr)
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            parseSingleMetaApiCandleObject(obj, symbol)?.let { rawChronological.add(it) }
        }

        if (!currentCandleJsonStr.isNullOrBlank()) {
            runCatching {
                val curObj = JSONObject(currentCandleJsonStr)
                parseSingleMetaApiCandleObject(curObj, symbol)?.let { rawChronological.add(it) }
            }
        }

        return normalizeToMt5SeriesIndexing(rawChronological, timeframe, symbol)
    }

    private fun parseSingleMetaApiCandleObject(
        obj: JSONObject,
        symbol: MarketSymbol
    ): Mt5RateBar? {
        val timeIso = obj.optString("time", "")
        val timeSec = parseIsoTimestampToSec(timeIso)
        if (timeSec <= 0L) return null
        val open = obj.optDouble("open", -1.0)
        val rawHigh = obj.optDouble("high", -1.0)
        val rawLow = obj.optDouble("low", -1.0)
        val close = obj.optDouble("close", -1.0)
        if (!open.isFinite() || !rawHigh.isFinite() || !rawLow.isFinite() || !close.isFinite()) return null
        if (open <= 0.0 || close <= 0.0 || rawHigh <= 0.0 || rawLow <= 0.0) return null

        val high = maxOf(rawHigh, open, close)
        val low = minOf(rawLow, open, close)
        val tickVol = obj.optLong("tickVolume", 15L).coerceAtLeast(1L)
        val realVol = obj.optLong("volume", tickVol).coerceAtLeast(1L)
        val spreadPts = obj.optInt("spread", computeRealSpreadEstimate(high, low, symbol)).coerceAtLeast(1)

        return Mt5RateBar(
            barIndex = 0,
            timeEpochSec = timeSec,
            open = roundToDigits(open, symbol.digits),
            high = roundToDigits(high, symbol.digits),
            low = roundToDigits(low, symbol.digits),
            close = roundToDigits(close, symbol.digits),
            tickVolume = tickVol,
            realVolume = realVol,
            spread = spreadPts
        )
    }

    private fun parseIsoTimestampToSec(isoStr: String): Long {
        if (isoStr.isBlank()) return 0L
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (pattern in patterns) {
            try {
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val parsed = sdf.parse(isoStr)
                if (parsed != null) return parsed.time / 1000L
            } catch (_: Exception) {
            }
        }
        return 0L
    }

    private fun parseBinanceKlines(
        jsonStr: String,
        symbol: MarketSymbol,
        timeframe: Timeframe
    ): List<Mt5RateBar> {
        val array = JSONArray(jsonStr)
        val rawChronological = mutableListOf<Mt5RateBar>()
        val total = array.length()
        for (i in 0 until total) {
            val item = array.optJSONArray(i) ?: continue
            if (item.length() < 6) continue
            val openTimeMs = item.optLong(0, 0L)
            if (openTimeMs <= 0L) continue
            val open = item.getString(1).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val rawHigh = item.getString(2).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val rawLow = item.getString(3).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val close = item.getString(4).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val high = maxOf(rawHigh, open, close)
            val low = minOf(rawLow, open, close)
            val volDouble = item.getString(5).toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 1.0
            val tradesCount = item.optLong(8, (volDouble * 10).toLong()).coerceAtLeast(1L)
            val spreadPts = computeRealSpreadEstimate(high, low, symbol)

            rawChronological.add(
                Mt5RateBar(
                    barIndex = 0,
                    timeEpochSec = openTimeMs / 1000L,
                    open = roundToDigits(open, symbol.digits),
                    high = roundToDigits(high, symbol.digits),
                    low = roundToDigits(low, symbol.digits),
                    close = roundToDigits(close, symbol.digits),
                    tickVolume = tradesCount,
                    realVolume = (volDouble * 100).toLong().coerceAtLeast(1L),
                    spread = spreadPts
                )
            )
        }
        return normalizeToMt5SeriesIndexing(rawChronological, timeframe, symbol)
    }

    private fun parseYahooChartJson(
        jsonStr: String,
        symbol: MarketSymbol,
        timeframe: Timeframe
    ): List<Mt5RateBar> {
        val root = JSONObject(jsonStr)
        val chart = root.getJSONObject("chart")
        val results = chart.optJSONArray("result") ?: return emptyList()
        if (results.length() == 0) return emptyList()

        val firstResult = results.getJSONObject(0)
        val timestamps = firstResult.optJSONArray("timestamp") ?: return emptyList()
        val quoteArr = firstResult
            .getJSONObject("indicators")
            .getJSONArray("quote")
        if (quoteArr.length() == 0) return emptyList()

        val quote = quoteArr.getJSONObject(0)
        val opens = quote.getJSONArray("open")
        val highs = quote.getJSONArray("high")
        val lows = quote.getJSONArray("low")
        val closes = quote.getJSONArray("close")
        val volumes = quote.optJSONArray("volume")

        val rawChronological = mutableListOf<Mt5RateBar>()
        val count = timestamps.length()
        val startIdx = (count - 520).coerceAtLeast(0)

        for (i in startIdx until count) {
            if (opens.isNull(i) || highs.isNull(i) || lows.isNull(i) || closes.isNull(i)) continue
            val timeSec = timestamps.optLong(i, 0L)
            if (timeSec <= 0L) continue
            val open = opens.optDouble(i, -1.0)
            val rawHigh = highs.optDouble(i, -1.0)
            val rawLow = lows.optDouble(i, -1.0)
            val close = closes.optDouble(i, -1.0)
            if (!open.isFinite() || !rawHigh.isFinite() || !rawLow.isFinite() || !close.isFinite()) continue
            if (open <= 0.0 || rawHigh <= 0.0 || rawLow <= 0.0 || close <= 0.0) continue

            val high = maxOf(rawHigh, open, close)
            val low = minOf(rawLow, open, close)
            val rawVol = if (volumes != null && !volumes.isNull(i)) volumes.optLong(i, 0L).coerceAtLeast(0L) else 0L
            val rangeTicks = ((high - low) / symbol.pointSize).takeIf { it.isFinite() }?.roundToInt()?.toLong()?.coerceAtLeast(15L) ?: 15L
            val tickVol = if (rawVol > 0L) rawVol else rangeTicks
            val spreadPts = computeRealSpreadEstimate(high, low, symbol)

            rawChronological.add(
                Mt5RateBar(
                    barIndex = 0,
                    timeEpochSec = timeSec,
                    open = roundToDigits(open, symbol.digits),
                    high = roundToDigits(high, symbol.digits),
                    low = roundToDigits(low, symbol.digits),
                    close = roundToDigits(close, symbol.digits),
                    tickVolume = tickVol,
                    realVolume = rawVol,
                    spread = spreadPts
                )
            )
        }

        return normalizeToMt5SeriesIndexing(rawChronological, timeframe, symbol)
    }

    private fun parseKrakenOhlcJson(
        jsonStr: String,
        symbol: MarketSymbol,
        timeframe: Timeframe
    ): List<Mt5RateBar> {
        val root = JSONObject(jsonStr)
        val errors = root.optJSONArray("error")
        if (errors != null && errors.length() > 0) return emptyList()

        val resultObj = root.optJSONObject("result") ?: return emptyList()
        var candleArray: JSONArray? = null
        val keys = resultObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k != "last") {
                candleArray = resultObj.optJSONArray(k)
                if (candleArray != null) break
            }
        }
        val array = candleArray ?: return emptyList()
        val rawChronological = mutableListOf<Mt5RateBar>()
        val count = array.length()
        val startIdx = (count - 500).coerceAtLeast(0)

        for (i in startIdx until count) {
            val item = array.optJSONArray(i) ?: continue
            if (item.length() < 7) continue
            val timeSec = item.optLong(0, 0L)
            if (timeSec <= 0L) continue
            val open = item.getString(1).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val rawHigh = item.getString(2).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val rawLow = item.getString(3).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val close = item.getString(4).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val high = maxOf(rawHigh, open, close)
            val low = minOf(rawLow, open, close)
            val volDouble = item.getString(6).toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 1.0
            val tradeCount = item.optLong(7, 15L).coerceAtLeast(1L)
            val spreadPts = computeRealSpreadEstimate(high, low, symbol)

            rawChronological.add(
                Mt5RateBar(
                    barIndex = 0,
                    timeEpochSec = timeSec,
                    open = roundToDigits(open, symbol.digits),
                    high = roundToDigits(high, symbol.digits),
                    low = roundToDigits(low, symbol.digits),
                    close = roundToDigits(close, symbol.digits),
                    tickVolume = tradeCount,
                    realVolume = (volDouble * 100).toLong().coerceAtLeast(1L),
                    spread = spreadPts
                )
            )
        }

        return normalizeToMt5SeriesIndexing(rawChronological, timeframe, symbol)
    }

    /**
     * Parser resmi untuk Bitfinex Public v2 API (`api-pub.bitfinex.com`):
     * Format array: [MTS, OPEN, CLOSE, HIGH, LOW, VOLUME]
     */
    private fun parseBitfinexCandlesJson(
        jsonStr: String,
        symbol: MarketSymbol,
        timeframe: Timeframe
    ): List<Mt5RateBar> {
        val array = JSONArray(jsonStr)
        val rawChronological = mutableListOf<Mt5RateBar>()
        val count = array.length()
        for (i in 0 until count) {
            val item = array.optJSONArray(i) ?: continue
            if (item.length() < 6) continue
            val timeSec = item.optLong(0, 0L) / 1000L
            if (timeSec <= 0L) continue
            val open = item.optDouble(1, -1.0)
            val close = item.optDouble(2, -1.0)
            val rawHigh = item.optDouble(3, -1.0)
            val rawLow = item.optDouble(4, -1.0)
            val volDouble = item.optDouble(5, 1.0).takeIf { it.isFinite() && it >= 0.0 } ?: 1.0
            if (!open.isFinite() || !close.isFinite() || !rawHigh.isFinite() || !rawLow.isFinite()) continue
            if (open <= 0.0 || close <= 0.0 || rawHigh <= 0.0 || rawLow <= 0.0) continue

            val high = maxOf(rawHigh, open, close)
            val low = minOf(rawLow, open, close)
            val tickVol = (volDouble * 25.0).toLong().coerceAtLeast(12L)
            val spreadPts = computeRealSpreadEstimate(high, low, symbol)

            rawChronological.add(
                Mt5RateBar(
                    barIndex = 0,
                    timeEpochSec = timeSec,
                    open = roundToDigits(open, symbol.digits),
                    high = roundToDigits(high, symbol.digits),
                    low = roundToDigits(low, symbol.digits),
                    close = roundToDigits(close, symbol.digits),
                    tickVolume = tickVol,
                    realVolume = (volDouble * 100.0).toLong().coerceAtLeast(1L),
                    spread = spreadPts
                )
            )
        }
        return normalizeToMt5SeriesIndexing(rawChronological, timeframe, symbol)
    }

    /**
     * Parser resmi untuk OKX Global v5 API (`www.okx.com`):
     * Format data: [ts_ms, open, high, low, close, vol, ...]
     * Untuk EURUSD (`USDT-EUR`), kuotasi adalah EUR per 1 USD (~0.8815), sehingga dikonversi presisi `1.0 / harga` menjadi EURUSD (~1.1344).
     */
    private fun parseOkxCandlesJson(
        jsonStr: String,
        symbol: MarketSymbol,
        timeframe: Timeframe
    ): List<Mt5RateBar> {
        val root = JSONObject(jsonStr)
        if (root.optString("code") != "0") return emptyList()
        val dataArr = root.optJSONArray("data") ?: return emptyList()
        val rawChronological = mutableListOf<Mt5RateBar>()
        val isInvertedPair = (symbol == MarketSymbol.EURUSD)

        for (i in 0 until dataArr.length()) {
            val item = dataArr.optJSONArray(i) ?: continue
            if (item.length() < 6) continue
            val timeSec = item.getString(0).toLongOrNull()?.div(1000L)?.takeIf { it > 0L } ?: continue
            val rOpen = item.getString(1).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val rHigh = item.getString(2).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val rLow = item.getString(3).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val rClose = item.getString(4).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val rVol = item.getString(5).toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 1.0

            val open = if (isInvertedPair) 1.0 / rOpen else rOpen
            val close = if (isInvertedPair) 1.0 / rClose else rClose
            val high = if (isInvertedPair) maxOf(1.0 / rLow, open, close) else maxOf(rHigh, open, close)
            val low = if (isInvertedPair) minOf(1.0 / rHigh, open, close) else minOf(rLow, open, close)
            val tickVol = (rVol * 15.0).toLong().coerceAtLeast(10L)
            val spreadPts = computeRealSpreadEstimate(high, low, symbol)

            rawChronological.add(
                Mt5RateBar(
                    barIndex = 0,
                    timeEpochSec = timeSec,
                    open = roundToDigits(open, symbol.digits),
                    high = roundToDigits(high, symbol.digits),
                    low = roundToDigits(low, symbol.digits),
                    close = roundToDigits(close, symbol.digits),
                    tickVolume = tickVol,
                    realVolume = (rVol * 100.0).toLong().coerceAtLeast(1L),
                    spread = spreadPts
                )
            )
        }
        return normalizeToMt5SeriesIndexing(rawChronological, timeframe, symbol)
    }

    /**
     * Parser resmi untuk KuCoin Spot v1 API (`api.kucoin.com`):
     * Format data: [time_sec, open, close, high, low, volume, turnover]
     */
    private fun parseKucoinCandlesJson(
        jsonStr: String,
        symbol: MarketSymbol,
        timeframe: Timeframe
    ): List<Mt5RateBar> {
        val root = JSONObject(jsonStr)
        if (root.optString("code") != "200000") return emptyList()
        val dataArr = root.optJSONArray("data") ?: return emptyList()
        val rawChronological = mutableListOf<Mt5RateBar>()
        val isInvertedPair = (symbol == MarketSymbol.EURUSD)

        for (i in 0 until dataArr.length()) {
            val item = dataArr.optJSONArray(i) ?: continue
            if (item.length() < 6) continue
            val timeSec = item.getString(0).toLongOrNull()?.takeIf { it > 0L } ?: continue
            val rOpen = item.getString(1).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val rClose = item.getString(2).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val rHigh = item.getString(3).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val rLow = item.getString(4).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            val rVol = item.getString(5).toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 1.0

            val open = if (isInvertedPair) 1.0 / rOpen else rOpen
            val close = if (isInvertedPair) 1.0 / rClose else rClose
            val high = if (isInvertedPair) maxOf(1.0 / rLow, open, close) else maxOf(rHigh, open, close)
            val low = if (isInvertedPair) minOf(1.0 / rHigh, open, close) else minOf(rLow, open, close)
            val tickVol = (rVol * 20.0).toLong().coerceAtLeast(10L)
            val spreadPts = computeRealSpreadEstimate(high, low, symbol)

            rawChronological.add(
                Mt5RateBar(
                    barIndex = 0,
                    timeEpochSec = timeSec,
                    open = roundToDigits(open, symbol.digits),
                    high = roundToDigits(high, symbol.digits),
                    low = roundToDigits(low, symbol.digits),
                    close = roundToDigits(close, symbol.digits),
                    tickVolume = tickVol,
                    realVolume = (rVol * 100.0).toLong().coerceAtLeast(1L),
                    spread = spreadPts
                )
            )
        }
        return normalizeToMt5SeriesIndexing(rawChronological, timeframe, symbol)
    }

    /**
     * Menormalisasi deret candle dari provider online agar 100% sesuai dengan standar MetaTrader 5:
     * 1. Mengurutkan berdasarkan waktu dari terlama ke terbaru (kronologis).
     * 2. Menggabungkan tick ekstra yang jatuh pada slot timeframe yang sama (contoh: Yahoo Finance
     *    sering menyisipkan tick kuotasi detik berjalan di akhir array pada periode candle yang sama,
     *    yang jika tidak digabung akan menggeser Candle [0] menjadi Candle [1]).
     * 3. Membalik urutan ke standar MT5 ArraySetAsSeries(true) di mana:
     *    - barIndex 0 = Candle paling kanan (sedang berjalan / forming)
     *    - barIndex 1 = Candle tutup terakhir (tepat di kiri barIndex 0)
     *    - barIndex 2..N = Candle historis ke arah kiri
     */
    private fun normalizeToMt5SeriesIndexing(
        rawBars: List<Mt5RateBar>,
        timeframe: Timeframe,
        symbol: MarketSymbol
    ): List<Mt5RateBar> {
        if (rawBars.isEmpty()) return emptyList()
        val periodSec = (timeframe.minutes * 60L).coerceAtLeast(60L)
        val sortedChronological = rawBars.sortedBy { it.timeEpochSec }

        val mergedByBucket = ArrayList<Mt5RateBar>(sortedChronological.size)
        for (bar in sortedChronological) {
            val bucketStartSec = (bar.timeEpochSec / periodSec) * periodSec
            val prev = mergedByBucket.lastOrNull()
            val prevBucketSec = prev?.let { (it.timeEpochSec / periodSec) * periodSec }

            if (prev != null && prevBucketSec == bucketStartSec) {
                // Gabungkan tick ke dalam candle periode yang sama (Open tetap dari awal candle, Close dari tick terbaru)
                val mergedHigh = maxOf(prev.high, bar.high)
                val mergedLow = minOf(prev.low, bar.low)
                mergedByBucket[mergedByBucket.lastIndex] = prev.copy(
                    timeEpochSec = bucketStartSec,
                    high = roundToDigits(mergedHigh, symbol.digits),
                    low = roundToDigits(mergedLow, symbol.digits),
                    close = roundToDigits(bar.close, symbol.digits),
                    tickVolume = maxOf(prev.tickVolume, bar.tickVolume),
                    realVolume = maxOf(prev.realVolume, bar.realVolume),
                    spread = computeRealSpreadEstimate(mergedHigh, mergedLow, symbol)
                )
            } else {
                mergedByBucket.add(bar.copy(timeEpochSec = bucketStartSec))
            }
        }

        return mergedByBucket
            .takeLast(500)
            .asReversed()
            .mapIndexed { idx, bar -> bar.copy(barIndex = idx) }
    }

    /**
     * 11. NEWS ENGINE ONLINE - Mengambil kalender ekonomi langsung dari ForexFactory JSON API
     * dan berita ekonomi langsung dari CNBC RSS. Tanpa artikel palsu/lokal!
     */
    suspend fun fetchLiveMacroNews(isOfflineTestMode: Boolean = false): NewsFetchOutcome = withContext(Dispatchers.IO) {
        if (isOfflineTestMode) {
            return@withContext NewsFetchOutcome.Error(
                endpointUrl = "https://offline-provider.invalid/news",
                httpStatusCode = 0,
                errorMessage = "Mode Uji Offline Aktif: Provider berita tidak dapat dijangkau."
            )
        }

        val ffUrl = "https://nfs.faireconomy.media/ff_calendar_thisweek.json"
        val cnbcUrl = "https://www.cnbc.com/id/20910258/device/rss/rss.html"
        val collected = mutableListOf<MacroNewsArticle>()
        var lastHttpCode = 0
        var primaryEndpoint = ffUrl

        try {
            val req = Request.Builder()
                .url(ffUrl)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                lastHttpCode = resp.code
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    if (body.isNotBlank()) {
                        collected.addAll(parseForexFactoryCalendarJson(body))
                    }
                }
            }
        } catch (_: Exception) {
        }

        try {
            val req = Request.Builder()
                .url(cnbcUrl)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (lastHttpCode == 0) {
                    lastHttpCode = resp.code
                    primaryEndpoint = cnbcUrl
                }
                if (resp.isSuccessful) {
                    val xml = resp.body?.string().orEmpty()
                    if (xml.isNotBlank()) {
                        collected.addAll(parseRssXmlForMacroNews(xml))
                    }
                }
            }
        } catch (e: Exception) {
            if (collected.isEmpty()) {
                return@withContext NewsFetchOutcome.Error(
                    endpointUrl = cnbcUrl,
                    httpStatusCode = lastHttpCode,
                    errorMessage = "Gagal memuat berita online: ${e.localizedMessage ?: "Jaringan terputus"}"
                )
            }
        }

        if (collected.isEmpty()) {
            return@withContext NewsFetchOutcome.Error(
                endpointUrl = primaryEndpoint,
                httpStatusCode = lastHttpCode,
                errorMessage = "Server berita tidak mengembalikan artikel (HTTP $lastHttpCode)."
            )
        }

        val nowSec = System.currentTimeMillis() / 1000L
        val staleThresholdSec = nowSec - (24L * 3600L) // Hapus otomatis event kalender & berita yang sudah lewat lebih dari 24 jam

        val sorted = collected
            .filter { it.publishedTimeEpochSec >= staleThresholdSec }
            .distinctBy { it.title }
            .sortedWith(
                compareByDescending<MacroNewsArticle> { it.impact == NewsImpactLevel.HIGH }
                    .thenByDescending { it.publishedTimeEpochSec >= nowSec } // Prioritaskan agenda hari ini & mendatang
                    .thenBy { if (it.publishedTimeEpochSec >= nowSec) it.publishedTimeEpochSec else -it.publishedTimeEpochSec }
            )
            .take(30)

        NewsFetchOutcome.Success(
            articles = sorted,
            endpointUrl = primaryEndpoint,
            httpStatusCode = if (lastHttpCode == 0) 200 else lastHttpCode,
            fetchedAtMs = System.currentTimeMillis()
        )
    }

    private fun parseForexFactoryCalendarJson(jsonStr: String): List<MacroNewsArticle> {
        val array = JSONArray(jsonStr)
        val out = mutableListOf<MacroNewsArticle>()
        val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)

        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val country = obj.optString("country", "")
            if (country !in listOf("USD", "EUR", "ALL")) continue

            val title = obj.optString("title", "").trim()
            if (title.isEmpty()) continue
            val impactStr = obj.optString("impact", "Low")
            val dateStr = obj.optString("date", "")
            val forecast = obj.optString("forecast", "").ifEmpty { "-" }
            val previous = obj.optString("previous", "").ifEmpty { "-" }

            val epochSec = runCatching {
                isoFormat.parse(dateStr)?.time?.div(1000L)
            }.getOrNull() ?: (System.currentTimeMillis() / 1000L)

            val impact = when (impactStr.lowercase(Locale.US)) {
                "high" -> NewsImpactLevel.HIGH
                "medium" -> NewsImpactLevel.MEDIUM
                else -> NewsImpactLevel.LOW
            }

            val lowerTitle = title.lowercase(Locale.US)
            val categoryTag = when {
                "fomc" in lowerTitle || "fed" in lowerTitle || "powell" in lowerTitle ->
                    "$country • Federal Reserve / FOMC"
                "rate" in lowerTitle || "yield" in lowerTitle || "monetary" in lowerTitle ->
                    "$country • Suku Bunga (Interest Rate)"
                "cpi" in lowerTitle || "pce" in lowerTitle || "inflation" in lowerTitle || "ppi" in lowerTitle ->
                    "$country • Inflasi (CPI/PCE)"
                "employment" in lowerTitle || "payroll" in lowerTitle || "jobless" in lowerTitle || "claims" in lowerTitle ->
                    "$country • Tenaga Kerja (NFP/Jobs)"
                "gdp" in lowerTitle || "pmi" in lowerTitle ->
                    "$country • Pertumbuhan & PMI"
                else -> "Kalender Ekonomi $country"
            }

            val sentiment = when {
                impact == NewsImpactLevel.HIGH && country == "USD" -> MacroSentiment.HAWKISH_USD_BEARISH_GOLD
                impact == NewsImpactLevel.HIGH && country == "EUR" -> MacroSentiment.ECB_HAWKISH_EUR_BID
                else -> MacroSentiment.NEUTRAL_WATCH
            }

            val symbols = if (country == "EUR") {
                listOf(MarketSymbol.EURUSD, MarketSymbol.XAUUSD)
            } else {
                listOf(MarketSymbol.XAUUSD, MarketSymbol.EURUSD)
            }

            out.add(
                MacroNewsArticle(
                    id = "ff_${country}_${i}_$epochSec",
                    title = "[$country] $title",
                    categoryTag = categoryTag,
                    affectedSymbols = symbols,
                    impact = impact,
                    sentiment = sentiment,
                    publishedTimeEpochSec = epochSec,
                    sourceName = "ForexFactory Live Calendar",
                    keyTakeaway = "Jadwal Rilis: $dateStr | Proyeksi (Forecast): $forecast | Sebelumnya (Previous): $previous"
                )
            )
        }
        return out
    }

    private fun parseRssXmlForMacroNews(xml: String): List<MacroNewsArticle> {
        val results = mutableListOf<MacroNewsArticle>()
        val itemRegex = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL)
        val titleRegex = Regex("<title><!\\[CDATA\\[(.*?)]]></title>|<title>(.*?)</title>")
        val descRegex = Regex("<description><!\\[CDATA\\[(.*?)]]></description>|<description>(.*?)</description>")
        val pubDateRegex = Regex("<pubDate>(.*?)</pubDate>")
        val rssDateFormat = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)

        val nowSec = System.currentTimeMillis() / 1000L
        val matches = itemRegex.findAll(xml).take(10)

        for ((idx, match) in matches.withIndex()) {
            val block = match.groupValues[1]
            val titleMatch = titleRegex.find(block)
            val rawTitle = (titleMatch?.groupValues?.get(1)?.ifEmpty { titleMatch.groupValues[2] } ?: "")
                .replace("&amp;", "&")
                .replace("&#039;", "'")
                .replace("&quot;", "\"")
                .trim()
            if (rawTitle.length < 12) continue

            val descMatch = descRegex.find(block)
            val rawDesc = (descMatch?.groupValues?.get(1)?.ifEmpty { descMatch.groupValues[2] } ?: "")
                .replace(Regex("<.*?>"), "")
                .trim()

            val pubDateStr = pubDateRegex.find(block)?.groupValues?.get(1)?.trim().orEmpty()
            val pubEpochSec = runCatching {
                rssDateFormat.parse(pubDateStr)?.time?.div(1000L)
            }.getOrNull() ?: (nowSec - idx * 300L)

            val lower = "$rawTitle $rawDesc".lowercase(Locale.US)
            val categoryTag = when {
                "fomc" in lower || "powell" in lower || "fed" in lower -> "Federal Reserve / FOMC"
                "rate" in lower || "yield" in lower || "treasury" in lower -> "Suku Bunga & Imbal Hasil (Yields)"
                "inflation" in lower || "cpi" in lower || "pce" in lower -> "Inflasi CPI AS"
                "jobs" in lower || "payroll" in lower || "unemployment" in lower -> "Tenaga Kerja AS (NFP)"
                "gold" in lower || "bullion" in lower || "precious" in lower -> "Arus Emas XAUUSD"
                "ecb" in lower || "euro" in lower || "lagarde" in lower -> "ECB / Zona Euro"
                else -> "Makro USD & Pasar Global"
            }

            val impact = when {
                "fomc" in lower || "fed" in lower || "rate" in lower || "cpi" in lower || "payroll" in lower -> NewsImpactLevel.HIGH
                "gold" in lower || "ecb" in lower || "yield" in lower || "dollar" in lower -> NewsImpactLevel.HIGH
                else -> NewsImpactLevel.MEDIUM
            }

            val sentiment = when {
                "cut" in lower || "dovish" in lower || "lower rate" in lower || "cool" in lower -> MacroSentiment.DOVISH_USD_BULLISH_GOLD
                "hike" in lower || "hawkish" in lower || "higher for longer" in lower || "surge" in lower -> MacroSentiment.HAWKISH_USD_BEARISH_GOLD
                "safe haven" in lower || "gold" in lower || "geopolit" in lower -> MacroSentiment.SAFE_HAVEN_GOLD_BID
                "ecb" in lower -> MacroSentiment.ECB_HAWKISH_EUR_BID
                else -> MacroSentiment.NEUTRAL_WATCH
            }

            val symbols = if ("ecb" in lower || "euro" in lower) {
                listOf(MarketSymbol.EURUSD, MarketSymbol.XAUUSD)
            } else {
                listOf(MarketSymbol.XAUUSD, MarketSymbol.EURUSD)
            }

            results.add(
                MacroNewsArticle(
                    id = "cnbc_rss_${pubEpochSec}_$idx",
                    title = rawTitle,
                    categoryTag = categoryTag,
                    affectedSymbols = symbols,
                    impact = impact,
                    sentiment = sentiment,
                    publishedTimeEpochSec = pubEpochSec,
                    sourceName = "CNBC Economy Live RSS",
                    keyTakeaway = if (rawDesc.length > 15) rawDesc.take(180) else "Berita pasar langsung dari RSS CNBC Economy."
                )
            )
        }
        return results
    }

    private fun computeRealSpreadEstimate(high: Double, low: Double, symbol: MarketSymbol): Int {
        if (!high.isFinite() || !low.isFinite() || high < low) return symbol.defaultSpreadPoints
        val barPts = ((high - low) / symbol.pointSize).takeIf { it.isFinite() }?.roundToInt()?.coerceAtLeast(1)
            ?: return symbol.defaultSpreadPoints
        val est = (barPts * 0.06).roundToInt()
        return est.coerceIn(symbol.defaultSpreadPoints / 2, symbol.defaultSpreadPoints * 3)
    }

    private fun roundToDigits(value: Double, digits: Int): Double {
        if (!value.isFinite()) return 0.0
        var factor = 1.0
        repeat(digits) { factor *= 10.0 }
        return (value * factor).roundToInt() / factor
    }

    companion object {
        const val OFFICIAL_GITHUB_REPO = "deckyp5758-eng/Pattern-PRO"
        private val REPO_SLUG_REGEX = Regex("""^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$""")
        private val METAAPI_ACCOUNT_ID_REGEX = Regex("""^[A-Za-z0-9._-]{3,128}$""")
        private val SEMVER_REGEX = Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:[-+].*)?$""")
        private val SHA256_HEX_REGEX = Regex("""\b([0-9a-fA-F]{64})\b""")
        private val ALLOWED_OTA_HOSTS = setOf(
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com"
        )

        fun isValidMetaApiAccountId(accountId: String): Boolean {
            val clean = accountId.trim()
            if (!METAAPI_ACCOUNT_ID_REGEX.matches(clean)) return false
            if (clean.contains("..")) return false
            return true
        }

        fun defaultAllowedOtaRepos(): Set<String> {
            val buildRepo = runCatching { normalizeRepoSlug(BuildConfig.GITHUB_REPOSITORY) }.getOrDefault("")
            return if (REPO_SLUG_REGEX.matches(buildRepo) && !buildRepo.startsWith("YOUR_GITHUB_USER")) {
                setOf(OFFICIAL_GITHUB_REPO, buildRepo)
            } else {
                setOf(OFFICIAL_GITHUB_REPO)
            }
        }

        fun maskCredentialId(id: String): String {
            val clean = id.trim()
            if (clean.isEmpty()) return ""
            return if (clean.length <= 4) "****" else "****${clean.takeLast(4)}"
        }

        fun redactSensitiveUrl(url: String, accountId: String): String {
            if (accountId.isBlank()) return url
            return url.replace(accountId, maskCredentialId(accountId))
        }

        fun sanitizeSensitiveText(text: String, accountId: String, authToken: String): String {
            var sanitized = text
            if (accountId.isNotBlank()) {
                sanitized = sanitized.replace(accountId, maskCredentialId(accountId))
            }
            if (authToken.isNotBlank()) {
                sanitized = sanitized.replace(authToken, "[REDACTED]")
            }
            return sanitized
        }

        fun normalizeRepoSlug(rawInput: String): String {
            return rawInput.trim()
                .removePrefix("https://github.com/")
                .removePrefix("http://github.com/")
                .removeSuffix(".git")
                .trim('/')
        }

        fun parseSemVer(tag: String): Triple<Int, Int, Int>? {
            val match = SEMVER_REGEX.matchEntire(tag.trim()) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            return Triple(major, minor, patch)
        }

        /**
         * Returns >0 if candidate > installed, 0 if equal, <0 if candidate < installed (downgrade).
         * Returns null if either version is non-SemVer.
         */
        fun compareSemVerTags(candidateTag: String, installedTag: String): Int? {
            val cand = parseSemVer(candidateTag) ?: return null
            val inst = parseSemVer(installedTag) ?: return null
            if (cand.first != inst.first) return cand.first.compareTo(inst.first)
            if (cand.second != inst.second) return cand.second.compareTo(inst.second)
            return cand.third.compareTo(inst.third)
        }

        fun isTrustedOtaDownloadUrl(
            url: String,
            allowedRepos: Set<String> = defaultAllowedOtaRepos()
        ): Boolean {
            if (url.isBlank()) return false
            return runCatching {
                val uri = URI(url.trim())
                val host = uri.host?.lowercase(Locale.US).orEmpty()
                if (!uri.scheme.equals("https", ignoreCase = true)) return@runCatching false
                if (!uri.userInfo.isNullOrEmpty()) return@runCatching false
                if (host !in ALLOWED_OTA_HOSTS) return@runCatching false
                val path = uri.path.orEmpty()
                if (host == "github.com") {
                    allowedRepos.any { repo ->
                        path.startsWith("/$repo/releases/", ignoreCase = true)
                    }
                } else {
                    path.isNotBlank()
                }
            }.getOrDefault(false)
        }

        fun isTrustedOtaReleasePageUrl(
            url: String,
            allowedRepos: Set<String> = defaultAllowedOtaRepos()
        ): Boolean {
            if (url.isBlank()) return false
            return runCatching {
                val uri = URI(url.trim())
                val host = uri.host?.lowercase(Locale.US).orEmpty()
                if (!uri.scheme.equals("https", ignoreCase = true)) return@runCatching false
                if (!uri.userInfo.isNullOrEmpty()) return@runCatching false
                if (host != "github.com") return@runCatching false
                val path = uri.path.orEmpty()
                allowedRepos.any { repo ->
                    path.equals("/$repo/releases", ignoreCase = true) ||
                        path.startsWith("/$repo/releases/", ignoreCase = true)
                }
            }.getOrDefault(false)
        }

        fun evaluateReleaseMetadata(
            cleanRepo: String,
            allowedRepos: Set<String>,
            installedTag: String,
            latestTag: String,
            releaseTitle: String,
            releaseNotes: String,
            publishedAt: String,
            htmlUrl: String,
            apkUrl: String,
            apkName: String,
            apkSizeMb: Double,
            expectedSha256: String,
            sha256AssetName: String,
            allowDowngrade: Boolean
        ): com.example.model.GitHubReleaseInfo {
            if (!REPO_SLUG_REGEX.matches(cleanRepo) || cleanRepo !in allowedRepos) {
                return com.example.model.GitHubReleaseInfo(
                    repository = cleanRepo,
                    installedTag = installedTag,
                    isChecking = false,
                    statusMessage = "Ditolak: Repositori OTA harus sesuai owner/repo resmi (${allowedRepos.first()})."
                )
            }

            if (apkUrl.isBlank()) {
                return com.example.model.GitHubReleaseInfo(
                    repository = cleanRepo,
                    installedTag = installedTag,
                    latestTag = latestTag,
                    releaseTitle = releaseTitle,
                    releaseNotes = releaseNotes,
                    publishedAt = publishedAt,
                    htmlReleaseUrl = htmlUrl,
                    isChecking = false,
                    statusMessage = "Release $latestTag ditemukan, namun belum ada file .apk terlampir."
                )
            }

            if (!isTrustedOtaDownloadUrl(apkUrl, allowedRepos)) {
                return com.example.model.GitHubReleaseInfo(
                    repository = cleanRepo,
                    installedTag = installedTag,
                    latestTag = latestTag,
                    htmlReleaseUrl = htmlUrl,
                    isChecking = false,
                    statusMessage = "Ditolak: URL unduhan APK bukan berasal dari host HTTPS GitHub yang terpercaya."
                )
            }

            val semVerCmp = compareSemVerTags(latestTag, installedTag)
            val isDowngrade = semVerCmp != null && semVerCmp < 0
            val isSameOrUnparseable = semVerCmp == null || semVerCmp == 0
            val isUpdateAllowed = when {
                semVerCmp == null -> false
                semVerCmp > 0 -> true
                isDowngrade && allowDowngrade -> true
                else -> false
            }

            val checksumWarning = if (expectedSha256.isBlank()) {
                " Peringatan: File/hash .sha256 tidak ditemukan pada rilis ini; verifikasi integritas otomatis tidak tersedia."
            } else {
                " Checksum SHA-256 tersedia (${expectedSha256.take(12)}…)."
            }

            val statusMsg = when {
                semVerCmp == null ->
                    "Tag rilis '$latestTag' tidak berformat SemVer yang valid (vX.Y.Z); pembaruan ditahan."
                isDowngrade && !allowDowngrade ->
                    "Downgrade diblokir: Versi rilis ($latestTag) lebih lama daripada terpasang ($installedTag). Aktifkan izin downgrade secara eksplisit jika benar-benar diperlukan."
                isDowngrade && allowDowngrade ->
                    "Peringatan Rollback Eksplisit: Versi rilis ($latestTag) lebih lama dari terpasang ($installedTag).$checksumWarning"
                semVerCmp > 0 ->
                    "Tersedia pembaruan APK versi $latestTag di GitHub Releases.$checksumWarning"
                isSameOrUnparseable ->
                    "Aplikasi sudah berada di versi terbaru ($installedTag).$checksumWarning"
                else ->
                    "Aplikasi sudah berada di versi terbaru ($installedTag)."
            }

            return com.example.model.GitHubReleaseInfo(
                repository = cleanRepo,
                installedTag = installedTag,
                latestTag = latestTag,
                releaseTitle = releaseTitle,
                releaseNotes = releaseNotes,
                publishedAt = publishedAt,
                apkDownloadUrl = if (isDowngrade && !allowDowngrade) "" else apkUrl,
                apkFileName = apkName,
                apkSizeMb = apkSizeMb,
                htmlReleaseUrl = htmlUrl,
                isUpdateAvailable = isUpdateAllowed,
                isChecking = false,
                statusMessage = statusMsg,
                expectedSha256 = expectedSha256,
                sha256AssetName = sha256AssetName,
                isChecksumAvailable = expectedSha256.isNotBlank(),
                isDowngradeDetected = isDowngrade,
                lastCheckedMs = System.currentTimeMillis()
            )
        }

        data class ReleaseAssetSelection(
            val apkUrl: String,
            val apkName: String,
            val apkSizeMb: Double,
            val shaUrl: String,
            val shaName: String
        )

        fun selectBestReleaseAssets(assets: JSONArray?): ReleaseAssetSelection {
            if (assets == null || assets.length() == 0) {
                return ReleaseAssetSelection("", "", 0.0, "", "")
            }
            data class RawAsset(val name: String, val url: String, val sizeBytes: Long)
            val apkAssets = mutableListOf<RawAsset>()
            val shaAssets = mutableListOf<RawAsset>()

            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "").trim()
                val downloadUrl = asset.optString("browser_download_url", "").trim()
                val sizeBytes = asset.optLong("size", 0L)
                if (name.isEmpty() || downloadUrl.isBlank()) continue
                when {
                    name.endsWith(".apk", ignoreCase = true) -> apkAssets.add(RawAsset(name, downloadUrl, sizeBytes))
                    name.endsWith(".sha256", ignoreCase = true) -> shaAssets.add(RawAsset(name, downloadUrl, sizeBytes))
                }
            }

            val selectedApk = apkAssets.firstOrNull {
                it.name.contains("release", ignoreCase = true) && !it.name.contains("debug", ignoreCase = true)
            } ?: apkAssets.firstOrNull {
                !it.name.contains("debug", ignoreCase = true)
            } ?: apkAssets.firstOrNull()

            val selectedSha = if (selectedApk != null) {
                shaAssets.firstOrNull { it.name.equals("${selectedApk.name}.sha256", ignoreCase = true) }
                    ?: shaAssets.firstOrNull {
                        it.name.contains("release", ignoreCase = true) && !it.name.contains("debug", ignoreCase = true)
                    }
                    ?: shaAssets.firstOrNull()
            } else {
                shaAssets.firstOrNull()
            }

            val sizeMb = if (selectedApk != null && selectedApk.sizeBytes > 0L) {
                ((selectedApk.sizeBytes / (1024.0 * 1024.0)) * 100.0).roundToInt() / 100.0
            } else {
                0.0
            }
            return ReleaseAssetSelection(
                apkUrl = selectedApk?.url.orEmpty(),
                apkName = selectedApk?.name.orEmpty(),
                apkSizeMb = sizeMb,
                shaUrl = selectedSha?.url.orEmpty(),
                shaName = selectedSha?.name.orEmpty()
            )
        }

        fun verifyApkUriSha256AndSignature(
            context: Context,
            apkUri: Uri,
            expectedSha256: String
        ): Pair<Boolean, String> {
            val tempFile = File.createTempFile("pattern_pro_ota_verify_", ".apk", context.cacheDir)
            return try {
                val input = context.contentResolver.openInputStream(apkUri)
                    ?: return false to "Tidak dapat membuka file APK yang dipilih."
                input.use { stream ->
                    tempFile.outputStream().use { output ->
                        stream.copyTo(output)
                    }
                }
                if (tempFile.length() == 0L) {
                    return false to "File APK kosong (0 byte) atau belum selesai diunduh."
                }
                verifyApkSha256AndSignature(context, tempFile, expectedSha256)
            } catch (e: Exception) {
                false to "Gagal membaca file APK: ${e.message ?: "kesalahan I/O"}"
            } finally {
                runCatching { tempFile.delete() }
            }
        }

        fun computeFileSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun verifyApkSha256AndSignature(
            context: Context,
            apkFile: File,
            expectedSha256: String
        ): Pair<Boolean, String> {
            if (!apkFile.exists()) return false to "File APK tidak ditemukan."
            if (expectedSha256.isNotBlank()) {
                val actual = computeFileSha256(apkFile)
                if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                    return false to "Verifikasi SHA-256 gagal! Hash file tidak cocok dengan rilis."
                }
            } else {
                return false to "Hash SHA-256 tidak tersedia sehingga integritas file APK tidak dapat diverifikasi."
            }

            val pm = context.packageManager
            val installedCertSha = getInstalledPackageSigningSha256(pm, context.packageName)
            val archiveCertSha = getApkArchiveSigningSha256(pm, apkFile.absolutePath)
            if (installedCertSha.isEmpty() || archiveCertSha.isEmpty()) {
                return false to "Sertifikat penandatangan APK tidak dapat dibaca untuk verifikasi."
            }
            if (!installedCertSha.equals(archiveCertSha, ignoreCase = true)) {
                return false to "Sertifikat penandatangan APK rilis TIDAK cocok dengan aplikasi terpasang!"
            }
            return true to "Integritas SHA-256 dan sertifikat penandatangan APK terverifikasi."
        }

        @Suppress("DEPRECATION")
        private fun getInstalledPackageSigningSha256(pm: PackageManager, pkgName: String): String {
            return runCatching {
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    PackageManager.GET_SIGNING_CERTIFICATES
                } else {
                    PackageManager.GET_SIGNATURES
                }
                val info = pm.getPackageInfo(pkgName, flags)
                extractSigningSha256(info)
            }.getOrDefault("")
        }

        @Suppress("DEPRECATION")
        private fun getApkArchiveSigningSha256(pm: PackageManager, apkPath: String): String {
            return runCatching {
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    PackageManager.GET_SIGNING_CERTIFICATES
                } else {
                    PackageManager.GET_SIGNATURES
                }
                val info = pm.getPackageArchiveInfo(apkPath, flags) ?: return ""
                extractSigningSha256(info)
            }.getOrDefault("")
        }

        @Suppress("DEPRECATION")
        private fun extractSigningSha256(info: android.content.pm.PackageInfo): String {
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners
            } else {
                info.signatures
            }
            val firstCert = signatures?.firstOrNull()?.toByteArray() ?: return ""
            val digest = MessageDigest.getInstance("SHA-256").digest(firstCert)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }

    fun getPinnedOfficialRepository(): String {
        val raw = runCatching { BuildConfig.GITHUB_REPOSITORY }.getOrDefault("").trim()
        val normalized = normalizeRepoSlug(raw)
        return if (REPO_SLUG_REGEX.matches(normalized) && !normalized.startsWith("YOUR_GITHUB_USER")) {
            normalized
        } else {
            OFFICIAL_GITHUB_REPO
        }
    }

    fun getAllowedOtaRepositories(): Set<String> {
        return setOf(OFFICIAL_GITHUB_REPO, getPinnedOfficialRepository())
    }

    fun getDefaultGitHubRepository(): String {
        val saved = normalizeRepoSlug(preferencesManager?.getGitHubRepository().orEmpty())
        if (saved.isNotBlank() && saved in getAllowedOtaRepositories()) return saved
        return getPinnedOfficialRepository()
    }

    fun saveCustomGitHubRepository(repo: String) {
        val normalized = normalizeRepoSlug(repo)
        if (normalized in getAllowedOtaRepositories()) {
            preferencesManager?.saveGitHubRepository(normalized)
        }
    }

    fun getInstalledReleaseTag(): String {
        val raw = runCatching { BuildConfig.APP_RELEASE_TAG }.getOrDefault("").trim()
        if (parseSemVer(raw) != null) return raw
        val versionName = runCatching { BuildConfig.VERSION_NAME }.getOrDefault("1.1.0").trim()
        val cleanVer = versionName.removePrefix("v").removePrefix("V")
        return if (parseSemVer(cleanVer) != null) "v$cleanVer" else "v1.1.0"
    }

    suspend fun checkLatestGitHubRelease(
        repoInput: String,
        allowDowngrade: Boolean = false
    ): com.example.model.GitHubReleaseInfo =
        withContext(Dispatchers.IO) {
            val installedTag = getInstalledReleaseTag()
            val cleanRepo = normalizeRepoSlug(repoInput)
            val allowedRepos = getAllowedOtaRepositories()

            if (!REPO_SLUG_REGEX.matches(cleanRepo) || cleanRepo !in allowedRepos) {
                return@withContext com.example.model.GitHubReleaseInfo(
                    repository = cleanRepo,
                    installedTag = installedTag,
                    isChecking = false,
                    statusMessage = "Ditolak: OTA hanya mengizinkan repositori resmi (${getPinnedOfficialRepository()})."
                )
            }

            val latestApiUrl = "https://api.github.com/repos/$cleanRepo/releases/latest"
            val fallbackReleasesUrl = "https://github.com/$cleanRepo/releases"

            fun buildGitHubGetRequest(url: String): Request {
                return Request.Builder()
                    .url(url)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "HUB-SmartPatternEnginePro/1.0 (Android OTA Updater)")
                    .get()
                    .build()
            }

            try {
                var releaseJson: JSONObject? = null
                var lastHttpCode = 0

                okHttpClient.newCall(buildGitHubGetRequest(latestApiUrl)).execute().use { response ->
                    lastHttpCode = response.code
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful && body.isNotBlank()) {
                        releaseJson = JSONObject(body)
                    }
                }

                // Fallback ke daftar rilis bila /releases/latest mengembalikan 404 (mis. prerelease atau rilis baru terbit)
                if (releaseJson == null && lastHttpCode == 404) {
                    val listApiUrl = "https://api.github.com/repos/$cleanRepo/releases?per_page=10"
                    okHttpClient.newCall(buildGitHubGetRequest(listApiUrl)).execute().use { listResp ->
                        val listBody = listResp.body?.string().orEmpty()
                        if (listResp.isSuccessful && listBody.isNotBlank()) {
                            val arr = JSONArray(listBody)
                            for (i in 0 until arr.length()) {
                                val candidate = arr.optJSONObject(i) ?: continue
                                if (!candidate.optBoolean("draft", false)) {
                                    releaseJson = candidate
                                    break
                                }
                            }
                        } else if (!listResp.isSuccessful) {
                            lastHttpCode = listResp.code
                        }
                    }
                }

                val json = releaseJson
                if (json == null) {
                    val msg = when (lastHttpCode) {
                        404 -> "Belum ada Release di GitHub ($cleanRepo) atau repositori bersifat Private."
                        403, 429 -> "Batas permintaan GitHub API tercapai (HTTP $lastHttpCode). Coba lagi sebentar atau buka halaman Releases langsung."
                        else -> "Gagal memeriksa GitHub Releases (HTTP $lastHttpCode)."
                    }
                    return@withContext com.example.model.GitHubReleaseInfo(
                        repository = cleanRepo,
                        installedTag = installedTag,
                        htmlReleaseUrl = fallbackReleasesUrl,
                        isChecking = false,
                        statusMessage = msg,
                        lastCheckedMs = System.currentTimeMillis()
                    )
                }

                val latestTag = json.optString("tag_name", "").trim()
                val title = json.optString("name", latestTag).trim()
                val notes = json.optString("body", "").trim()
                val publishedAt = json.optString("published_at", "").replace("T", " ").removeSuffix("Z")
                val htmlUrl = json.optString("html_url", fallbackReleasesUrl)

                val assetSelection = selectBestReleaseAssets(json.optJSONArray("assets"))
                val apkUrl = assetSelection.apkUrl
                val apkName = assetSelection.apkName
                val apkSizeMb = assetSelection.apkSizeMb
                val shaUrl = assetSelection.shaUrl
                val shaName = assetSelection.shaName

                var expectedSha256 = ""
                if (shaUrl.isNotBlank() && isTrustedOtaDownloadUrl(shaUrl, allowedRepos)) {
                    runCatching {
                        val shaReq = Request.Builder()
                            .url(shaUrl)
                            .header("User-Agent", "HUB-SmartPatternEnginePro/1.0 (Android OTA Updater)")
                            .get()
                            .build()
                        okHttpClient.newCall(shaReq).execute().use { shaResp ->
                            if (shaResp.isSuccessful) {
                                val shaBody = shaResp.body?.string().orEmpty()
                                expectedSha256 = SHA256_HEX_REGEX.find(shaBody)?.groupValues?.get(1).orEmpty().lowercase(Locale.US)
                            }
                        }
                    }
                }
                if (expectedSha256.isBlank()) {
                    expectedSha256 = SHA256_HEX_REGEX.find(notes)?.groupValues?.get(1).orEmpty().lowercase(Locale.US)
                }

                evaluateReleaseMetadata(
                    cleanRepo = cleanRepo,
                    allowedRepos = allowedRepos,
                    installedTag = installedTag,
                    latestTag = latestTag,
                    releaseTitle = title,
                    releaseNotes = notes,
                    publishedAt = publishedAt,
                    htmlUrl = htmlUrl,
                    apkUrl = apkUrl,
                    apkName = apkName,
                    apkSizeMb = apkSizeMb,
                    expectedSha256 = expectedSha256,
                    sha256AssetName = shaName,
                    allowDowngrade = allowDowngrade
                )
            } catch (e: Exception) {
                com.example.model.GitHubReleaseInfo(
                    repository = cleanRepo,
                    installedTag = installedTag,
                    htmlReleaseUrl = fallbackReleasesUrl,
                    isChecking = false,
                    statusMessage = "Gagal terhubung ke GitHub API: ${e.message ?: "Periksa koneksi internet"}",
                    lastCheckedMs = System.currentTimeMillis()
                )
            }
        }
}

