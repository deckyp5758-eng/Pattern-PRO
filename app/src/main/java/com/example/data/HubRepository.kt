package com.example.data

import android.content.Context
import android.net.Uri
import com.example.data.local.CustomNewsEventEntity
import com.example.data.local.HubDao
import com.example.data.local.SavedSignalSnapshotEntity
import com.example.data.local.UserPreferencesManager
import com.example.data.remote.LiveMarketAndNewsService
import com.example.domain.SystemDiagnosticGuard
import com.example.model.BrokerContractSpec
import com.example.model.MacroNewsArticle
import com.example.model.MacroSentiment
import com.example.model.MarketSymbol
import com.example.model.Mt5RateBar
import com.example.model.NewsDataStatus
import com.example.model.NewsImpactLevel
import com.example.model.OnlineDataProvider
import com.example.model.SignalOutcomeStatus
import com.example.model.Timeframe
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class HubRepository(
    private val hubDao: HubDao,
    private val preferencesManager: UserPreferencesManager? = null,
    private val remoteService: LiveMarketAndNewsService = LiveMarketAndNewsService(preferencesManager)
) {
    val savedSignalLogs: Flow<List<SavedSignalSnapshotEntity>> = hubDao.observeSignalLogs()
    val customNewsEvents: Flow<List<CustomNewsEventEntity>> = hubDao.observeCustomNewsEvents()

    private val fetchMutex = Mutex()
    private val newsMutex = Mutex()

    private var cachedNews: List<MacroNewsArticle>? = null
    private var lastNewsFetchTimeMs: Long = 0L

    companion object {
        private const val NEWS_CACHE_TTL_MS = 5 * 60 * 1000L
    }

    fun isMetaApiConfigured(): Boolean = remoteService.isMetaApiConfigured()

    fun hasCustomMetaApiCredentials(): Boolean = remoteService.hasCustomCredentials()

    fun getMetaApiAccountId(): String = remoteService.getMetaApiAccountId()

    fun getMetaApiAuthToken(): String = remoteService.getMetaApiAuthToken()

    fun setCustomMetaApiCredentials(accountId: String, token: String, region: String? = null) {
        remoteService.setCustomMetaApiCredentials(accountId, token, region)
    }

    fun clearCustomMetaApiCredentials() {
        remoteService.clearCustomMetaApiCredentials()
    }

    fun getDefaultGitHubRepository(): String = remoteService.getDefaultGitHubRepository()

    fun saveCustomGitHubRepository(repo: String) {
        remoteService.saveCustomGitHubRepository(repo)
    }

    fun getSavedSelectedProvider(): OnlineDataProvider? {
        val savedId = preferencesManager?.getSelectedProvider().orEmpty()
        return OnlineDataProvider.entries.find { it.id == savedId || it.name == savedId }
    }

    fun saveSelectedProvider(provider: OnlineDataProvider) {
        preferencesManager?.saveSelectedProvider(provider.id)
    }

    fun getSavedBrokerSuffix(): String {
        return preferencesManager?.getBrokerSuffix() ?: ".sml"
    }

    fun saveBrokerSuffix(suffix: String) {
        preferencesManager?.saveBrokerSuffix(suffix)
    }

    fun isTradeNotificationsEnabled(): Boolean {
        return preferencesManager?.isTradeNotificationsEnabled() ?: true
    }

    fun saveTradeNotificationsEnabled(enabled: Boolean) {
        preferencesManager?.saveTradeNotificationsEnabled(enabled)
    }

    fun isAllowOtaDowngrade(): Boolean {
        return preferencesManager?.isAllowOtaDowngrade() ?: false
    }

    fun saveAllowOtaDowngrade(enabled: Boolean) {
        preferencesManager?.saveAllowOtaDowngrade(enabled)
    }

    fun isSimpleCockpitMode(): Boolean {
        return preferencesManager?.isSimpleCockpitMode() ?: true
    }

    fun saveSimpleCockpitMode(enabled: Boolean) {
        preferencesManager?.saveSimpleCockpitMode(enabled)
    }

    fun getPreferredAccountBalance(): Double {
        return preferencesManager?.getPreferredAccountBalance() ?: 1000.0
    }

    fun savePreferredAccountBalance(balance: Double) {
        preferencesManager?.savePreferredAccountBalance(balance)
    }

    fun getPreferredRiskPercent(): Double {
        return preferencesManager?.getPreferredRiskPercent() ?: 1.0
    }

    fun savePreferredRiskPercent(riskPct: Double) {
        preferencesManager?.savePreferredRiskPercent(riskPct)
    }

    fun getMaskedMetaApiAccountIdHint(): String = preferencesManager?.getMaskedAccountIdHint().orEmpty()

    fun getMaskedMetaApiTokenHint(): String = preferencesManager?.getMaskedTokenHint().orEmpty()

    fun getInstalledReleaseTag(): String = remoteService.getInstalledReleaseTag()

    suspend fun checkLatestGitHubRelease(repoInput: String, allowDowngrade: Boolean = isAllowOtaDowngrade()) =
        remoteService.checkLatestGitHubRelease(repoInput, allowDowngrade)

    fun verifyDownloadedApkUri(context: Context, apkUri: Uri, expectedSha256: String): Pair<Boolean, String> =
        LiveMarketAndNewsService.verifyApkUriSha256AndSignature(context, apkUri, expectedSha256)

    data class NewsFetchBundle(
        val articles: List<MacroNewsArticle>,
        val status: NewsDataStatus,
        val fetchedAtMs: Long,
        val detailMessage: String
    )

    sealed class BundleFetchOutcome {
        data class Success(
            val symbol: MarketSymbol,
            val provider: OnlineDataProvider,
            val ratesByTimeframe: Map<Timeframe, List<Mt5RateBar>>,
            val primaryEndpointUrl: String,
            val httpStatusCode: Int,
            val serverFetchTimeMs: Long,
            val newsArticles: List<MacroNewsArticle>,
            val wasNewsServedFromCache: Boolean,
            val fetchDurationMs: Long,
            val newsStatus: NewsDataStatus = if (wasNewsServedFromCache) NewsDataStatus.CACHE_FRESH else if (newsArticles.isNotEmpty()) NewsDataStatus.LIVE_FRESH else NewsDataStatus.OFFLINE_EMPTY,
            val newsStatusDetail: String = "",
            val brokerContractSpec: BrokerContractSpec? = null
        ) : BundleFetchOutcome()

        data class Error(
            val symbol: MarketSymbol,
            val provider: OnlineDataProvider,
            val endpointUrl: String,
            val httpStatusCode: Int,
            val errorMessage: String,
            val failedAtMs: Long
        ) : BundleFetchOutcome()
    }

    /**
     * Mengambil seluruh 5 timeframe (M1, M5, M15, M30, H1) secara terkoordinasi dengan Mutex
     * agar tidak pernah terjadi tumpang tindih permintaan atau data antar-timeframe yang belang.
     */
    suspend fun fetchCompleteSymbolBundle(
        symbol: MarketSymbol,
        provider: OnlineDataProvider,
        activeTimeframe: Timeframe,
        forceRefreshNews: Boolean = false
    ): BundleFetchOutcome = fetchMutex.withLock {
        val startMs = System.currentTimeMillis()
        coroutineScope {
            val tfJobs = Timeframe.entries.associateWith { tf ->
                async {
                    val firstTry = remoteService.fetchSymbolRates(symbol, tf, provider)
                    if (firstTry is LiveMarketAndNewsService.RatesFetchOutcome.Success || provider.isOfflineTestMode) {
                        firstTry
                    } else {
                        // Satu kali percobaan ulang otomatis jika salah satu timeframe mengalami gangguan sesaat
                        remoteService.fetchSymbolRates(symbol, tf, provider)
                    }
                }
            }
            val newsJob = async { getOrFetchMacroNews(forceRefreshNews, provider.isOfflineTestMode) }

            val ratesMap = mutableMapOf<Timeframe, List<Mt5RateBar>>()
            var firstError: LiveMarketAndNewsService.RatesFetchOutcome.Error? = null
            var activeUrl = remoteService.buildProviderUrl(symbol, activeTimeframe, provider)
            var activeHttpCode = 200
            var serverFetchMs = System.currentTimeMillis()
            var activeBrokerSpec: BrokerContractSpec? = null

            for ((tf, deferred) in tfJobs) {
                when (val res = deferred.await()) {
                    is LiveMarketAndNewsService.RatesFetchOutcome.Success -> {
                        val bar1Close = res.bars.getOrNull(1)?.close ?: 0.0
                        if (SystemDiagnosticGuard.isPriceMatchingSymbol(symbol, bar1Close)) {
                            ratesMap[tf] = res.bars
                            if (res.brokerContractSpec != null && activeBrokerSpec == null) {
                                activeBrokerSpec = res.brokerContractSpec
                            }
                            if (tf == activeTimeframe) {
                                activeUrl = res.endpointUrl
                                activeHttpCode = res.httpStatusCode
                                serverFetchMs = res.serverFetchTimestampMs
                                if (res.brokerContractSpec != null) {
                                    activeBrokerSpec = res.brokerContractSpec
                                }
                            }
                        } else {
                            firstError = LiveMarketAndNewsService.RatesFetchOutcome.Error(
                                provider = provider,
                                endpointUrl = res.endpointUrl,
                                httpStatusCode = res.httpStatusCode,
                                errorMessage = "Data harga ($bar1Close) tidak sesuai dengan simbol ${symbol.code} (ditolak agar tidak salah data).",
                                failedAtMs = System.currentTimeMillis()
                            )
                        }
                    }
                    is LiveMarketAndNewsService.RatesFetchOutcome.Error -> {
                        if (firstError == null || tf == activeTimeframe) {
                            firstError = res
                        }
                    }
                }
            }

            // Jujur 100%: Jika timeframe aktif gagal, kembalikan Error jujur tanpa data palsu
            if (!ratesMap.containsKey(activeTimeframe) || ratesMap.isEmpty()) {
                val err = firstError
                return@coroutineScope BundleFetchOutcome.Error(
                    symbol = symbol,
                    provider = provider,
                    endpointUrl = err?.endpointUrl ?: activeUrl,
                    httpStatusCode = err?.httpStatusCode ?: 0,
                    errorMessage = err?.errorMessage ?: "Provider ${provider.displayName} sedang offline atau tidak dapat diakses.",
                    failedAtMs = System.currentTimeMillis()
                )
            }

            val newsBundle = newsJob.await()
            val duration = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)

            BundleFetchOutcome.Success(
                symbol = symbol,
                provider = provider,
                ratesByTimeframe = ratesMap.toMap(),
                primaryEndpointUrl = activeUrl,
                httpStatusCode = activeHttpCode,
                serverFetchTimeMs = serverFetchMs,
                newsArticles = newsBundle.articles,
                wasNewsServedFromCache = newsBundle.status == NewsDataStatus.CACHE_FRESH || newsBundle.status == NewsDataStatus.CACHE_STALE,
                fetchDurationMs = duration,
                newsStatus = newsBundle.status,
                newsStatusDetail = newsBundle.detailMessage,
                brokerContractSpec = activeBrokerSpec
            )
        }
    }

    /**
     * Mengambil pembaruan langsung dari server online untuk 1 timeframe aktif
     * dengan validasi kecocokan harga simbol.
     */
    suspend fun pollSingleTimeframeFromServer(
        symbol: MarketSymbol,
        timeframe: Timeframe,
        provider: OnlineDataProvider
    ): LiveMarketAndNewsService.RatesFetchOutcome {
        val res = remoteService.fetchSymbolRates(symbol, timeframe, provider)
        if (res is LiveMarketAndNewsService.RatesFetchOutcome.Success) {
            val closePrice = res.bars.getOrNull(1)?.close ?: 0.0
            if (!SystemDiagnosticGuard.isPriceMatchingSymbol(symbol, closePrice)) {
                return LiveMarketAndNewsService.RatesFetchOutcome.Error(
                    provider = provider,
                    endpointUrl = res.endpointUrl,
                    httpStatusCode = res.httpStatusCode,
                    errorMessage = "Data polling ($closePrice) ditolak karena tidak cocok dengan simbol ${symbol.code}.",
                    failedAtMs = System.currentTimeMillis()
                )
            }
        }
        return res
    }

    suspend fun clearNewsCache() = newsMutex.withLock {
        cachedNews = null
        lastNewsFetchTimeMs = 0L
    }

    suspend fun resolveNewsStateForTest(
        forceRefresh: Boolean,
        isOfflineTestMode: Boolean
    ): NewsFetchBundle = getOrFetchMacroNews(forceRefresh, isOfflineTestMode)

    private suspend fun getOrFetchMacroNews(
        forceRefresh: Boolean,
        isOfflineTestMode: Boolean
    ): NewsFetchBundle = newsMutex.withLock {
        if (isOfflineTestMode) {
            return@withLock NewsFetchBundle(
                articles = emptyList(),
                status = NewsDataStatus.OFFLINE_EMPTY,
                fetchedAtMs = 0L,
                detailMessage = "Mode Uji Offline Aktif: Feed berita tidak dapat dijangkau."
            )
        }
        val now = System.currentTimeMillis()
        val existing = cachedNews
        if (!forceRefresh && existing != null && (now - lastNewsFetchTimeMs) < NEWS_CACHE_TTL_MS) {
            return@withLock NewsFetchBundle(
                articles = existing,
                status = NewsDataStatus.CACHE_FRESH,
                fetchedAtMs = lastNewsFetchTimeMs,
                detailMessage = "Menggunakan cache berita lokal (< 5 menit)."
            )
        }
        return@withLock when (val outcome = remoteService.fetchLiveMacroNews(false)) {
            is LiveMarketAndNewsService.NewsFetchOutcome.Success -> {
                cachedNews = outcome.articles
                lastNewsFetchTimeMs = outcome.fetchedAtMs
                NewsFetchBundle(
                    articles = outcome.articles,
                    status = NewsDataStatus.LIVE_FRESH,
                    fetchedAtMs = outcome.fetchedAtMs,
                    detailMessage = "Tersinkronisasi langsung dengan feed berita online."
                )
            }
            is LiveMarketAndNewsService.NewsFetchOutcome.Error -> {
                if (!existing.isNullOrEmpty()) {
                    NewsFetchBundle(
                        articles = existing,
                        status = NewsDataStatus.CACHE_STALE,
                        fetchedAtMs = lastNewsFetchTimeMs,
                        detailMessage = "Feed berita gagal disegarkan (${outcome.errorMessage}); menampilkan cache lama."
                    )
                } else {
                    NewsFetchBundle(
                        articles = emptyList(),
                        status = NewsDataStatus.OFFLINE_EMPTY,
                        fetchedAtMs = 0L,
                        detailMessage = outcome.errorMessage
                    )
                }
            }
        }
    }

    suspend fun saveClosedCandleSnapshot(entity: SavedSignalSnapshotEntity) {
        hubDao.insertSignalLog(entity)
    }

    suspend fun updateSignalOutcome(
        id: Int,
        status: SignalOutcomeStatus,
        outcomePrice: Double,
        evaluatedAtMs: Long = System.currentTimeMillis()
    ) {
        hubDao.updateSignalOutcome(
            id = id,
            status = status.code,
            outcomePrice = outcomePrice,
            evaluatedAtMs = evaluatedAtMs
        )
    }

    suspend fun deleteSignalLog(id: Int) {
        hubDao.deleteSignalLogById(id)
    }

    suspend fun clearAllSignalLogs() {
        hubDao.clearAllSignalLogs()
    }

    suspend fun addCustomMacroNewsEvent(
        title: String,
        categoryTag: String,
        targetSymbolCode: String,
        impactLevel: NewsImpactLevel,
        sentiment: MacroSentiment,
        takeawayNote: String
    ) {
        hubDao.insertCustomNewsEvent(
            CustomNewsEventEntity(
                title = title,
                categoryTag = categoryTag,
                targetSymbolCode = targetSymbolCode,
                impactLevel = impactLevel.name,
                sentimentCode = sentiment.name,
                takeawayNote = takeawayNote
            )
        )
    }
}
