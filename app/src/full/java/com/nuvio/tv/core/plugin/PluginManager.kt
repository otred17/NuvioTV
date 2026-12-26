package com.nuvio.tv.core.plugin

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.plugin.cloudstream.toNuvioType
import com.nuvio.tv.core.plugin.cloudstream.tvTypeFromString
import com.nuvio.tv.core.plugin.cloudstream.ExternalExtensionLoader
import com.nuvio.tv.core.plugin.cloudstream.ExternalExtensionRunner
import com.nuvio.tv.core.plugin.cloudstream.CloudStreamPartialReplay
import com.nuvio.tv.core.plugin.cloudstream.cloudStreamParallelism
import com.nuvio.tv.core.plugin.cloudstream.cloudStreamRoute
import com.nuvio.tv.core.plugin.cloudstream.cloudStreamSpecialist
import com.nuvio.tv.core.plugin.cloudstream.cloudStreamPriorityOrder
import com.nuvio.tv.core.plugin.cloudstream.ExternalRepoParser
import com.nuvio.tv.core.plugin.cloudstream.normalizeExternalRepoLink
import com.nuvio.tv.core.plugin.cloudstream.unwrapExternalRepoLink
import com.nuvio.tv.core.plugin.cloudstream.isExternalRepoShortCode
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.nuvio.tv.data.local.PluginDataStore
import com.nuvio.tv.data.local.PluginSyncProfile
import com.nuvio.tv.domain.model.ExternalPluginEntry
import com.nuvio.tv.domain.model.LocalScraperResult
import com.nuvio.tv.domain.model.PluginManifest
import com.nuvio.tv.domain.model.PluginRepository
import com.nuvio.tv.domain.model.RemotePluginInfo
import com.nuvio.tv.domain.model.RepositoryType
import com.nuvio.tv.domain.model.ScraperInfo
import com.nuvio.tv.domain.model.ScraperManifestInfo
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.scraperIdFromPluginBingeGroup
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "PluginManager"
// Scrapers are network-bound, not CPU-bound. Running more concurrently lets slow
// providers overlap with fast ones instead of batching in groups of 5. OkHttp's
// dispatcher + the providers' own internal parallelism stay the real bottleneck.
private const val MAX_CONCURRENT_SCRAPERS = 10
private const val MAX_RESULT_ITEMS = 150
private const val MAX_RESPONSE_SIZE = 5 * 1024 * 1024L
// Outer safety-net timeout for scrapers. The runner now internally caps loadLinks
// at 60s and returns partial links. This outer cap only fires if the runner hangs
// outside of loadLinks (e.g. slow TMDB enrichment, slow search). Generous to avoid
// cancelling the runner's coroutine before it can return accumulated links.
private const val SCRAPER_TIMEOUT_MS = 120_000L
private const val MANIFEST_SUFFIX = "/manifest.json"
private val pluginUserAgent = "Nuvio/${BuildConfig.VERSION_NAME.ifBlank { "dev" }} NuvioTV/1.0"

@Singleton
class PluginManager @Inject constructor(
    private val dataStore: PluginDataStore,
    private val runtime: PluginRuntime,
    private val pluginSyncService: com.nuvio.tv.core.sync.PluginSyncService,
    private val authManager: com.nuvio.tv.core.auth.AuthManager,
    private val externalRepoParser: ExternalRepoParser,
    private val externalExtensionLoader: ExternalExtensionLoader,
    private val externalExtensionRunner: ExternalExtensionRunner,
    @ApplicationContext private val appContext: Context
) {
    private val moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()
    
    private val manifestAdapter = moshi.adapter(PluginManifest::class.java)
    
    private val httpClient = OkHttpClient.Builder()
        .dns(com.nuvio.tv.core.network.IPv4FirstDns())
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(((b.toInt() shr 4) and 0xF).toString(16))
            sb.append((b.toInt() and 0xF).toString(16))
        }
        return sb.toString()
    }

    /**
     * Normalize custom protocol schemes to https://.
     * External repos often use schemes like "cloudstreamrepo://" or "stremio://".
     */
    private fun sanitizeScheme(url: String): String {
        val trimmed = normalizeExternalRepoLink(url)
        // Replace any non-http(s) scheme with https://
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd > 0) {
            val scheme = trimmed.substring(0, schemeEnd).lowercase()
            if (scheme != "http" && scheme != "https") {
                return "https://${trimmed.substring(schemeEnd + 3)}"
            }
        }
        return trimmed
    }

    /**
     * Check if the input looks like a short code rather than a URL.
     * Short codes are alphanumeric strings without slashes, dots (other than in a domain),
     * or protocol schemes — e.g. "cspr", "0094", "megarepo".
     */
    private fun isShortCode(input: String): Boolean {
        return isExternalRepoShortCode(unwrapExternalRepoLink(input))
    }

    /**
     * Resolve a short code by following the redirect from cutt.ly/{code}.
     * Returns the resolved URL or null if resolution fails.
     */
    private fun resolveShortCode(code: String): String? {
        return try {
            // Use a client that does NOT follow redirects so we can read the Location header
            val noRedirectClient = httpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()

            val request = Request.Builder()
                .url("https://cutt.ly/$code")
                .header("User-Agent", pluginUserAgent)
                .build()

            noRedirectClient.newCall(request).execute().use { response ->
                if (response.code in setOf(301, 302, 303, 307, 308)) {
                    val location = response.header("Location")
                    if (!location.isNullOrBlank()) {
                        Log.d(TAG, "Short code '$code' resolved to: $location")
                        return sanitizeScheme(response.request.url.resolve(location)?.toString() ?: location)
                    }
                }
                // Some shorteners return 200 with a meta refresh or JS redirect
                // Try following redirects as fallback
                Log.d(TAG, "Short code '$code' returned ${response.code}, trying with redirects")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve short code '$code': ${e.message}")
            null
        } ?: try {
            // Fallback: follow redirects and see where we end up
            val request = Request.Builder()
                .url("https://cutt.ly/$code")
                .header("User-Agent", pluginUserAgent)
                .build()

            httpClient.newCall(request).execute().use { response ->
                val finalUrl = response.request.url.toString()
                if (finalUrl != "https://cutt.ly/$code" && response.isSuccessful) {
                    Log.d(TAG, "Short code '$code' resolved via redirect chain to: $finalUrl")
                    sanitizeScheme(finalUrl)
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Fallback resolve for short code '$code' failed: ${e.message}")
            null
        }
    }

    private fun canonicalizeManifestUrl(url: String): String {
        val trimmed = sanitizeScheme(url).trimEnd('/')
        val parsed = trimmed.toHttpUrlOrNull()
        if (parsed != null) {
            if (parsed.encodedPath.trimEnd('/').endsWith(MANIFEST_SUFFIX, ignoreCase = true)) return parsed.toString()
            return parsed.newBuilder().encodedPath(parsed.encodedPath.trimEnd('/') + MANIFEST_SUFFIX).build().toString()
        }
        return if (trimmed.endsWith(MANIFEST_SUFFIX, ignoreCase = true)) trimmed else "$trimmed$MANIFEST_SUFFIX"
    }

    /**
     * Canonicalize a URL for deduplication. For NuvioTV-style URLs (that don't end in .json),
     * appends /manifest.json. For URLs already ending in .json (external repos), keeps them as-is.
     */
    private fun canonicalizeRepoUrl(url: String): String {
        val trimmed = sanitizeScheme(url).trimEnd('/')
        // If URL already ends with a .json file, it's likely an external repo URL — keep as-is
        if (trimmed.toHttpUrlOrNull()?.pathSegments?.lastOrNull()?.endsWith(".json", ignoreCase = true) == true) {
            return trimmed
        }
        // Otherwise canonicalize as NuvioTV manifest
        return canonicalizeManifestUrl(trimmed)
    }

    private fun normalizeUrl(url: String): String {
        val canonical = canonicalizeRepoUrl(url)
        return canonical.toHttpUrlOrNull()?.newBuilder()?.fragment(null)?.build()?.toString() ?: canonical
    }
    
    // Single-flight map to prevent duplicate scraper executions
    private class ScraperFlight(
        val result: kotlinx.coroutines.Deferred<List<LocalScraperResult>>,
        val partials: CloudStreamPartialReplay<List<LocalScraperResult>>
    )
    private val inFlightScrapers = ConcurrentHashMap<String, ScraperFlight>()
    
    // Semaphore to limit concurrent scrapers
    private val scraperSemaphore = Semaphore(MAX_CONCURRENT_SCRAPERS)
    // Keep DEX concurrency inside the existing global ten-scraper budget.
    // Low-memory/weak TV boxes retain the original conservative four slots.
    private val externalDexSlots = Semaphore(resolveCloudStreamParallelism())

    private fun resolveCloudStreamParallelism(): Int {
        val limit = runCatching {
            val manager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
            cloudStreamParallelism(
                lowMemory = manager.isLowRamDevice || info.lowMemory,
                totalRamMb = info.totalMem / (1024L * 1024L),
                memoryClassMb = manager.memoryClass,
                cores = Runtime.getRuntime().availableProcessors()
            )
        }.getOrDefault(4)
        Log.d(TAG, "CloudStream parallel provider limit: $limit")
        return limit
    }

    
    @OptIn(ExperimentalCoroutinesApi::class)
    private val pluginDispatcher: CoroutineDispatcher =
        Executors.newFixedThreadPool(MAX_CONCURRENT_SCRAPERS) { runnable ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "plugin-worker").apply {
                isDaemon = true
            }
        }.asCoroutineDispatcher()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val scraperOrchestrationDispatcher: CoroutineDispatcher =
        Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_SCRAPERS)
    
    // Flow of all repositories
    val repositories: Flow<List<PluginRepository>> = dataStore.repositories
    
    // Flow of all scrapers belonging to an installed repository (excludes orphaned rows)
    val scrapers: Flow<List<ScraperInfo>> = combine(
        dataStore.scrapers,
        dataStore.repositories
    ) { scraperList, repoList ->
        val repoIds = repoList.mapTo(HashSet(repoList.size)) { it.id }
        scraperList.filter { it.repositoryId in repoIds }
    }
    
    // Flow of plugins enabled state
    val pluginsEnabled: Flow<Boolean> = dataStore.pluginsEnabled

    val groupStreamsByRepository: Flow<Boolean> = dataStore.groupStreamsByRepository
    
    private val syncScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )

    var isSyncingFromRemote = false

    /** Prevents concurrent reconciliation from StartupSyncService and AccountViewModel */
    private val reconcileMutex = Mutex()

    @Volatile
    private var pendingPushAfterSync = false

    /**
     * Call after setting isSyncingFromRemote = false to push any changes
     * that were made during reconciliation (e.g. repo removals).
     */
    fun flushPendingSync() {
        if (pendingPushAfterSync) {
            pendingPushAfterSync = false
            Log.d(TAG, "flushPendingSync: firing deferred push")
            triggerRemoteSync()
        }
    }

    /** Drops a deferred push from a plugin pull that was cancelled before it finished. */
    fun discardPendingSync() {
        pendingPushAfterSync = false
    }

    private var syncJob: kotlinx.coroutines.Job? = null

    private fun triggerRemoteSync() {
        if (isSyncingFromRemote) {
            Log.d(TAG, "triggerRemoteSync: skipped (syncing from remote), will push after sync")
            pendingPushAfterSync = true
            return
        }
        if (!authManager.isAuthenticated) {
            Log.d(TAG, "triggerRemoteSync: skipped (not authenticated, state=${authManager.authState.value})")
            return
        }
        Log.d(TAG, "triggerRemoteSync: scheduling push in 500ms")
        syncJob?.cancel()
        val pinnedProfileId = PluginSyncProfile.current()
        syncJob = syncScope.launch(pinnedProfileId?.let(::PluginSyncProfile) ?: kotlin.coroutines.EmptyCoroutineContext) {
            kotlinx.coroutines.delay(500)
            val result = pluginSyncService.pushToRemote()
            Log.d(TAG, "triggerRemoteSync: push result=${result.isSuccess} ${result.exceptionOrNull()?.message ?: ""}")
        }
    }

    // Combined flow of enabled scrapers
    val enabledScrapers: Flow<List<ScraperInfo>> = combine(
        scrapers, repositories, pluginsEnabled
    ) { scraperList, repositoryList, enabled ->
        val activeRepos = repositoryList.filter { it.enabled }.mapTo(hashSetOf()) { it.id }
        if (enabled) scraperList.filter { it.enabled && (it.type != RepositoryType.EXTERNAL_DEX ||
            (it.manifestEnabled && it.repositoryId in activeRepos)) } else emptyList()
    }

    suspend fun restoreCloudStreamAutomaticSearch() {
        reconcileMutex.withLock { dataStore.restoreCloudStreamAutomaticSearch() }
    }

    // Warm only installed, enabled DEX extensions while details are visible.
    // No speculative link requests and no boot-time work on weak devices.
    suspend fun warmCloudStreamForTitle(id: String, mediaType: String) = coroutineScope {
        restoreCloudStreamAutomaticSearch()
        val dex = enabledScrapers.first().filter { it.type == RepositoryType.EXTERNAL_DEX }
        if (dex.isEmpty()) return@coroutineScope
        launch(Dispatchers.IO) { externalExtensionRunner.warmIdentity(id, mediaType) }
        for (scraper in dex) {
            currentCoroutineContext().ensureActive()
            withContext(pluginDispatcher) { externalExtensionLoader.ensureExtractorsLoaded(listOf(scraper.id)) }
            delay(25)
        }
    }

    /**
     * Add a new repository from manifest URL.
     * Auto-detects format: tries NuvioTV manifest first, then external repo format.
     */
    suspend fun addRepository(manifestUrl: String): Result<PluginRepository> =
        reconcileMutex.withLock { addRepositoryLocked(manifestUrl, retryIncomplete = true) }

    private suspend fun addRepositoryLocked(manifestUrl: String, retryIncomplete: Boolean = false): Result<PluginRepository> = withContext(Dispatchers.IO) {
        try {
            // Resolve short codes (e.g. "cspr", "0094") via cutt.ly redirect
            val resolvedUrl = if (isShortCode(manifestUrl)) {
                Log.d(TAG, "Input looks like a short code: '$manifestUrl'")
                resolveShortCode(unwrapExternalRepoLink(manifestUrl))
                    ?: return@withContext Result.failure(
                        PluginRepositoryProblem(PluginRepositoryProblem.Kind.SHORT_CODE)
                    )
            } else {
                sanitizeScheme(manifestUrl).trimEnd('/')
            }

            val sanitizedUrl = resolvedUrl.trimEnd('/')
            val existingRepository = dataStore.repositories.first()
                .find { normalizeUrl(it.url) == normalizeUrl(sanitizedUrl) }
            if (existingRepository != null) {
                if (retryIncomplete && existingRepository.type == RepositoryType.EXTERNAL_DEX) {
                    val count = dataStore.scrapers.first().count { it.repositoryId == existingRepository.id }
                    if (count < existingRepository.scraperCount || count == 0 || existingRepository.lastUpdated == 0L) {
                        return@withContext refreshExternalRepository(existingRepository).map {
                            dataStore.repositories.first().first { repo -> repo.id == existingRepository.id }
                        }
                    }
                }
                return@withContext Result.success(existingRepository)
            }
            val filename = sanitizedUrl.toHttpUrlOrNull()?.pathSegments?.lastOrNull().orEmpty()
            val isExplicitJsonFile = filename.endsWith(".json", ignoreCase = true)
                    && !filename.equals("manifest.json", ignoreCase = true)
            // A CloudStream deep link or resolved short link can point at an extensionless endpoint.
            val preferExternal = isExplicitJsonFile || isShortCode(manifestUrl) ||
                manifestUrl.trim().startsWith("cloudstreamrepo://", ignoreCase = true)

            // If the URL points to a specific .json file (not manifest.json),
            // try external format first to avoid a wasted 404 on the NuvioTV path.
            if (preferExternal) {
                Log.d(TAG, "Trying external repository format first")
                val externalResult = externalRepoParser.tryParse(sanitizedUrl)
                if (externalResult != null) {
                    return@withContext addExternalRepository(sanitizedUrl, externalResult)
                }
            }

            // Try NuvioTV format (with canonicalized /manifest.json URL)
            val canonicalManifestUrl = if (isExplicitJsonFile) sanitizedUrl else canonicalizeManifestUrl(sanitizedUrl)
            Log.d(TAG, "Trying NuvioTV manifest: $canonicalManifestUrl")

            val manifest = fetchManifest(canonicalManifestUrl)
            if (manifest != null) {
                return@withContext addNuvioRepository(canonicalManifestUrl, manifest)
            }

            // If we haven't tried external format yet, try it now
            if (!preferExternal) {
                val externalResult = externalRepoParser.tryParse(sanitizedUrl)
                if (externalResult != null) {
                    return@withContext addExternalRepository(sanitizedUrl, externalResult)
                }
            }
            if (canonicalManifestUrl != sanitizedUrl) {
                val manifestResult = externalRepoParser.tryParse(canonicalManifestUrl)
                if (manifestResult != null) {
                    return@withContext addExternalRepository(canonicalManifestUrl, manifestResult)
                }
            }

            Result.failure(PluginRepositoryProblem(PluginRepositoryProblem.Kind.UNRECOGNIZED))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add repository: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Add a repository with a type hint from Supabase sync.
     * Skips wrong detection paths when the type is already known,
     * making reconciliation faster and more resilient to network issues.
     */
    private suspend fun addRepositoryWithTypeHint(
        manifestUrl: String,
        typeHint: RepositoryType?
    ): Result<PluginRepository> = withContext(Dispatchers.IO) {
        try {
            val sanitizedUrl = sanitizeScheme(manifestUrl).trimEnd('/')

            when (typeHint) {
                RepositoryType.EXTERNAL_DEX -> {
                    Log.d(TAG, "addRepositoryWithTypeHint: EXTERNAL_DEX hint, trying external format: $sanitizedUrl")
                    val externalResult = externalRepoParser.tryParse(sanitizedUrl)
                    if (externalResult != null) {
                        return@withContext addExternalRepository(sanitizedUrl, externalResult)
                    }
                    // Hint was wrong or parse failed — fall through to auto-detect
                    Log.w(TAG, "addRepositoryWithTypeHint: EXTERNAL_DEX hint failed, falling back to auto-detect")
                }
                RepositoryType.NUVIO_JS -> {
                    Log.d(TAG, "addRepositoryWithTypeHint: NUVIO_JS hint, trying manifest: $sanitizedUrl")
                    val canonicalManifestUrl = canonicalizeManifestUrl(sanitizedUrl)
                    val manifest = fetchManifest(canonicalManifestUrl)
                    if (manifest != null) {
                        return@withContext addNuvioRepository(canonicalManifestUrl, manifest)
                    }
                    Log.w(TAG, "addRepositoryWithTypeHint: NUVIO_JS hint failed, falling back to auto-detect")
                }
                null -> { /* No hint — use auto-detect */ }
            }

            // Fall back to full auto-detection
            addRepositoryLocked(sanitizedUrl)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add repository with hint: ${e.message}", e)
            Result.failure(e)
        }
    }

    private suspend fun addNuvioRepository(
        canonicalManifestUrl: String,
        manifest: PluginManifest
    ): Result<PluginRepository> {
        val existingRepo = dataStore.repositories.first()
            .find { normalizeUrl(it.url) == normalizeUrl(canonicalManifestUrl) }
        if (existingRepo != null) {
            Log.d(TAG, "NuvioTV repository already exists: ${existingRepo.name} (${existingRepo.url})")
            return Result.success(existingRepo)
        }

        val repo = PluginRepository(
            id = UUID.randomUUID().toString(),
            name = manifest.name,
            url = canonicalManifestUrl,
            enabled = true,
            lastUpdated = System.currentTimeMillis(),
            scraperCount = manifest.scrapers.size,
            type = RepositoryType.NUVIO_JS
        )

        dataStore.addRepository(repo)
        downloadJsScrapers(repo.id, canonicalManifestUrl, manifest.scrapers)

        Log.d(TAG, "NuvioTV repository added: ${repo.name} with ${manifest.scrapers.size} scrapers")
        triggerRemoteSync()
        return Result.success(repo)
    }

    private suspend fun addExternalRepository(
        repoUrl: String,
        parseResult: com.nuvio.tv.core.plugin.cloudstream.ExternalRepoParseResult
    ): Result<PluginRepository> {
        // Prevent duplicate repos by URL
        val existingRepo = dataStore.repositories.first()
            .find { normalizeUrl(it.url) == normalizeUrl(repoUrl) }
        if (existingRepo != null) {
            Log.d(TAG, "External repository already exists: ${existingRepo.name} (${existingRepo.url})")
            return Result.success(existingRepo)
        }

        val repo = PluginRepository(
            id = UUID.randomUUID().toString(),
            name = parseResult.name,
            url = repoUrl,
            description = parseResult.description,
            enabled = true,
            // Mark incomplete until the download and each advertised list succeeds.
            lastUpdated = 0L,
            scraperCount = parseResult.plugins.size,
            type = RepositoryType.EXTERNAL_DEX
        )

        dataStore.addRepository(repo)
        val downloaded = downloadDexExtensions(repo.id, parseResult.plugins)
        if (downloaded == 0) {
            // Keep no empty newly-installed repository; user can retry the same URL.
            dataStore.removeRepository(repo.id)
            return Result.failure(PluginRepositoryProblem(PluginRepositoryProblem.Kind.DOWNLOADS))
        }
        val complete = downloaded == parseResult.plugins.size && parseResult.failedLists == 0 && parseResult.invalidEntries == 0
        val updatedRepo = repo.copy(lastUpdated = if (complete) System.currentTimeMillis() else 0L)
        dataStore.updateRepository(updatedRepo)
        Log.d(TAG, "External repository added: ${repo.name} with $downloaded extensions")
        triggerRemoteSync()
        if (!complete) {
            return Result.failure(PluginRepositoryProblem(PluginRepositoryProblem.Kind.PARTIAL, downloaded, parseResult.plugins.size, parseResult.failedLists, parseResult.invalidEntries))
        }
        return Result.success(updatedRepo)
    }
    
    /**
     * Remove a repository and its scrapers
     */
    suspend fun removeRepository(repoId: String) =
        reconcileMutex.withLock { removeRepositoryLocked(repoId) }

    private suspend fun removeRepositoryLocked(repoId: String) {
        val scraperList = dataStore.scrapers.first()
        val repo = dataStore.repositories.first().find { it.id == repoId }

        // Remove all scrapers from this repo
        scraperList.filter { it.repositoryId == repoId }.forEach { scraper ->
            if (scraper.type == RepositoryType.EXTERNAL_DEX || repo?.type == RepositoryType.EXTERNAL_DEX) {
                externalExtensionLoader.deleteExtension(scraper.id)
            } else {
                dataStore.deleteScraperCode(scraper.id)
            }
        }

        // Remove scrapers from list
        val updatedScrapers = scraperList.filter { it.repositoryId != repoId }
        dataStore.saveScrapers(updatedScrapers)

        // Remove repository
        dataStore.removeRepository(repoId)

        // Push synchronously when user-initiated (not during reconciliation)
        // to prevent the next sync pull from re-adding the removed repo
        if (!isSyncingFromRemote && authManager.isAuthenticated) {
            Log.d(TAG, "removeRepository: pushing removal to remote synchronously")
            pluginSyncService.pushToRemote()
        } else if (isSyncingFromRemote) {
            pendingPushAfterSync = true
        }
    }

    
    /**
     * Reconcile local plugin repos with the remote list from Supabase.
     * @param remotePlugins list of remote plugin info (URL + optional type hint)
     * @param removeMissingLocal if true, remove local repos not in the remote list
     */
    suspend fun reconcileWithRemoteRepoUrls(
        remotePlugins: List<RemotePluginInfo>,
        removeMissingLocal: Boolean = true
    ) = reconcileMutex.withLock {
        val normalizedRemote = remotePlugins
            .map { it.copy(url = canonicalizeRepoUrl(it.url)) }
            .filter { it.url.isNotEmpty() }
            .distinctBy { normalizeUrl(it.url) }
        val remoteUrlSet = normalizedRemote.map { normalizeUrl(it.url) }.toSet()

        val initialLocalRepos = dataStore.repositories.first()
        val initialLocalByNormalizedUrl = initialLocalRepos.associateBy { normalizeUrl(it.url) }
        val shouldRemoveMissingLocal = if (removeMissingLocal && normalizedRemote.isEmpty() && initialLocalRepos.isNotEmpty()) {
            Log.w(
                TAG,
                "reconcileWithRemoteRepoUrls: remote list empty while local has ${initialLocalRepos.size} repos; preserving local plugins"
            )
            false
        } else {
            removeMissingLocal
        }

        if (shouldRemoveMissingLocal) {
            initialLocalRepos
                .filter { normalizeUrl(it.url) !in remoteUrlSet }
                .forEach { repo ->
                    Log.d(TAG, "reconcile: removing local repo not in remote: ${repo.name} (${repo.url})")
                    removeRepositoryLocked(repo.id)
                }
        }

        normalizedRemote.forEach { remotePlugin ->
            if (initialLocalByNormalizedUrl[normalizeUrl(remotePlugin.url)] == null) {
                val typeHint = remotePlugin.repoType?.let {
                    try { RepositoryType.valueOf(it) } catch (_: Exception) { null }
                }
                val result = addRepositoryWithTypeHint(remotePlugin.url, typeHint)
                if (result.isFailure) {
                    Log.e(TAG, "reconcile: failed to add repo ${remotePlugin.url}: ${result.exceptionOrNull()?.message}")
                }
            }
        }

        val currentRepos = dataStore.repositories.first()
        val currentByNormalizedUrl = currentRepos.associateBy { normalizeUrl(it.url) }
        val remoteOrderedRepos = normalizedRemote
            .mapNotNull { currentByNormalizedUrl[normalizeUrl(it.url)] }
        val extras = currentRepos
            .filter { normalizeUrl(it.url) !in remoteUrlSet }

        val reordered = if (shouldRemoveMissingLocal) remoteOrderedRepos else remoteOrderedRepos + extras
        if (reordered.map { it.id } != currentRepos.map { it.id }) {
            dataStore.saveRepositories(reordered)
        }
        pruneOrphanedScrapersLocked(reordered)
    }

    private suspend fun deleteScraperArtifact(scraper: ScraperInfo) {
        if (scraper.type == RepositoryType.EXTERNAL_DEX) {
            externalExtensionLoader.deleteExtension(scraper.id)
        } else {
            dataStore.deleteScraperCode(scraper.id)
        }
    }

    private suspend fun pruneOrphanedScrapersLocked(
        repositories: List<PluginRepository>? = null
    ) {
        val validRepoIds = (repositories ?: dataStore.repositories.first())
            .mapTo(HashSet()) { it.id }
        val currentScrapers = dataStore.scrapers.first()
        val orphaned = currentScrapers.filter { it.repositoryId !in validRepoIds }
        if (orphaned.isEmpty()) return
        Log.w(TAG, "Pruning ${orphaned.size} orphaned scraper(s) with no matching repository")
        orphaned.forEach { deleteScraperArtifact(it) }
        dataStore.saveScrapers(currentScrapers.filter { it.repositoryId in validRepoIds })
    }

    /** Convenience overload for plain URL lists (no type hints) */
    @JvmName("reconcileWithRemoteRepoUrlStrings")
    suspend fun reconcileWithRemoteRepoUrls(
        remoteUrls: List<String>,
        removeMissingLocal: Boolean = true
    ) {
        reconcileWithRemoteRepoUrls(
            remotePlugins = remoteUrls.map { RemotePluginInfo(url = it) },
            removeMissingLocal = removeMissingLocal
        )
    }
    
    /**
     * Refresh a repository - re-download manifest and scrapers
     */
    suspend fun refreshRepository(repoId: String): Result<Unit> =
        reconcileMutex.withLock { refreshRepositoryLocked(repoId) }

    /**
     * Refresh every installed repository once per process, like addon manifests are
     * refreshed on startup. Runs sequentially because scraper writes replace the
     * whole list and concurrent repository downloads would drop each other's rows.
     */
    suspend fun refreshAllRepositories() {
        reconcileMutex.withLock { pruneOrphanedScrapersLocked() }
        val now = System.currentTimeMillis()
        val activeScrapers = scrapers.first()
        val repos = dataStore.repositories.first()
            .filter { repo ->
                val due = now - repo.lastUpdated !in 0 until STARTUP_REFRESH_MIN_AGE_MS
                // lastUpdated is written even when some code downloads fail, so retry
                // recent repositories that are missing scraper rows.
                val missingScrapers =
                    activeScrapers.count { scraper -> scraper.repositoryId == repo.id } < repo.scraperCount
                due || missingScrapers
            }
        Log.d(TAG, "Startup plugin refresh: ${repos.size} repositories")
        repos.forEach { repo ->
            // Lock per repository so a long sweep does not block add/remove/toggle for minutes.
            reconcileMutex.withLock { refreshRepositoryLocked(repo.id) }
        }
    }

    private suspend fun refreshRepositoryLocked(repoId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val repo = dataStore.repositories.first().find { it.id == repoId }
                ?: return@withContext Result.failure(Exception("Repository not found"))

            if (repo.type == RepositoryType.EXTERNAL_DEX) {
                return@withContext refreshExternalRepository(repo)
            }

            val manifest = fetchManifest(repo.url)
                ?: return@withContext Result.failure(Exception("Failed to fetch manifest"))

            // Update repository
            val updatedRepo = repo.copy(
                name = manifest.name,
                lastUpdated = System.currentTimeMillis(),
                scraperCount = manifest.scrapers.size
            )
            dataStore.updateRepository(updatedRepo)

            // Re-download scrapers
            downloadJsScrapers(repo.id, repo.url, manifest.scrapers)

            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Failed to refresh repository: ${e.message}", e)
            Result.failure(e)
        }
    }

    private suspend fun refreshExternalRepository(repo: PluginRepository): Result<Unit> {
        val parseResult = externalRepoParser.tryParse(repo.url)
            ?: return Result.failure(PluginRepositoryProblem(PluginRepositoryProblem.Kind.UNRECOGNIZED))
        val downloaded = downloadDexExtensions(repo.id, parseResult.plugins)
        if (downloaded == 0) {
            return Result.failure(PluginRepositoryProblem(PluginRepositoryProblem.Kind.DOWNLOADS))
        }
        val complete = downloaded == parseResult.plugins.size &&
            parseResult.failedLists == 0 && parseResult.invalidEntries == 0
        val updatedRepo = repo.copy(
            name = parseResult.name,
            description = parseResult.description,
            lastUpdated = if (complete) System.currentTimeMillis() else repo.lastUpdated,
            scraperCount = if (complete) parseResult.plugins.size else maxOf(repo.scraperCount, parseResult.plugins.size)
        )
        dataStore.updateRepository(updatedRepo)
        return if (complete) Result.success(Unit) else Result.failure(
            PluginRepositoryProblem(PluginRepositoryProblem.Kind.PARTIAL, downloaded, parseResult.plugins.size, parseResult.failedLists, parseResult.invalidEntries)
        )
    }
    
    /**
     * Toggle scraper enabled state
     */
    suspend fun toggleScraper(scraperId: String, enabled: Boolean) =
        reconcileMutex.withLock {
            val scraperList = dataStore.scrapers.first()
            val updatedScrapers = scraperList.map { scraper ->
                if (scraper.id == scraperId) scraper.copy(enabled = enabled) else scraper
            }
            dataStore.saveScrapers(updatedScrapers)
        }

    /**
     * Toggle all scrapers belonging to a repository
     */
    suspend fun toggleAllScrapersForRepo(repoId: String, enabled: Boolean) =
        reconcileMutex.withLock {
            val scraperList = dataStore.scrapers.first()
            val updatedScrapers = scraperList.map { scraper ->
                if (scraper.repositoryId == repoId) scraper.copy(enabled = enabled) else scraper
            }
            dataStore.saveScrapers(updatedScrapers)
        }

    /**
     * Toggle plugins globally enabled
     */
    suspend fun setPluginsEnabled(enabled: Boolean) {
        dataStore.setPluginsEnabled(enabled)
    }

    suspend fun setGroupStreamsByRepository(enabled: Boolean) {
        dataStore.setGroupStreamsByRepository(enabled)
    }

    /**
     * Remember a plugin provider the user actually played.
     * The most-played provider then starts before the others, and its binge group
     * lets autoplay continue that same provider on the next episode.
     */
    fun recordPluginProviderPlay(stream: Stream) {
        recordPluginProviderPlay(stream.behaviorHints?.bingeGroup)
    }

    fun recordPluginProviderPlay(bingeGroup: String?) {
        val scraperId = scraperIdFromPluginBingeGroup(bingeGroup) ?: return
        syncScope.launch {
            runCatching { dataStore.recordPluginProviderPlay(scraperId) }
                .onFailure { error -> Log.w(TAG, "Failed to record plugin provider play", error) }
        }
    }

    private suspend fun scrapersInRunOrder(
        scrapers: List<ScraperInfo>,
        priorityBingeGroup: String?
    ): List<ScraperInfo> {
        if (scrapers.size < 2) return scrapers
        val stats = runCatching { dataStore.pluginProviderPlayStats() }.getOrElse { emptyMap() }
        return scrapers.orderForPluginPlayback(
            id = { it.id },
            priorityBingeGroup = priorityBingeGroup,
            stats = stats
        )
    }

    /**
     * Execute all enabled scrapers for a given media
     */
    suspend fun executeScrapers(
        tmdbId: String,
        mediaType: String,
        season: Int? = null,
        episode: Int? = null,
        priorityBingeGroup: String? = null
    ): List<LocalScraperResult> = coroutineScope {
        if (!dataStore.pluginsEnabled.first()) {
            return@coroutineScope emptyList()
        }
        
        restoreCloudStreamAutomaticSearch()
        val enabledScraperList = scrapersInRunOrder(
            enabledScrapers.first().filter { it.supportsType(mediaType) },
            priorityBingeGroup
        )
        
        if (enabledScraperList.isEmpty()) {
            return@coroutineScope emptyList()
        }
        
        Log.d(TAG, "Executing ${enabledScraperList.size} scrapers for $mediaType:$tmdbId")

        // Preload all extractors from EXTERNAL_DEX repos before any scraper runs
        val dexScraperIds = enabledScraperList
            .filter { it.type == RepositoryType.EXTERNAL_DEX }
            .map { it.id }
        if (dexScraperIds.isNotEmpty()) {
            // Also load ALL dex scrapers from the same repos (not just enabled ones)
            // since extractors can live in any .cs3 file
            val allDexIds = scrapers.first()
                .filter { it.type == RepositoryType.EXTERNAL_DEX }
                .map { it.id }
            withContext(Dispatchers.IO) {
                externalExtensionLoader.ensureExtractorsLoaded(allDexIds)
            }
        }

        val results = enabledScraperList.map { scraper ->
            async(scraperOrchestrationDispatcher) {
                executeScraperWithSingleFlight(scraper, tmdbId, mediaType, season, episode)
            }
        }.awaitAll()
        
        results.flatten()
            .distinctBy { it.url }
            .take(MAX_RESULT_ITEMS)
    }
    
    /**
     * Execute all enabled scrapers and emit results as each scraper completes.
     * Returns a Flow that emits (scraperName, results) pairs.
     */
    fun executeScrapersStreaming(
        tmdbId: String,
        mediaType: String,
        season: Int? = null,
        episode: Int? = null,
        priorityBingeGroup: String? = null,
        preferredPluginOnly: Boolean = false
    ): Flow<Pair<ScraperInfo, List<LocalScraperResult>>> = channelFlow {
        restoreCloudStreamAutomaticSearch()
        val enabledList = enabledScrapers.first().filter { it.supportsType(mediaType) }
        
        if (enabledList.isEmpty() || !dataStore.pluginsEnabled.first()) {
            return@channelFlow
        }

        val stats = runCatching { dataStore.pluginProviderPlayStats() }.getOrElse { emptyMap() }
        val plan = enabledList.planPluginRun(
            id = { it.id },
            priorityBingeGroup = priorityBingeGroup,
            stats = stats,
            preferredOnly = preferredPluginOnly
        )
        val preferred = plan.preferred
        if (preferred != null && preferredPluginOnly) {
            Log.d(TAG, "Trying preferred plugin first: ${preferred.name}")
            preloadDexExtractors(listOf(preferred))
            val results = try {
                executeScraperWithSingleFlight(preferred, tmdbId, mediaType, season, episode) { partial ->
                    if (partial.isNotEmpty()) trySend(preferred to partial)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "Preferred plugin ${preferred.name} failed: ${error.message}")
                emptyList()
            }
            if (results.isNotEmpty()) {
                Log.d(TAG, "Preferred plugin ${preferred.name} returned ${results.size}; skipping ${plan.others.size} scrapers")
                send(preferred to results)
                return@channelFlow
            }
            Log.d(TAG, "Preferred plugin ${preferred.name} returned nothing; running ${plan.others.size} other scrapers")
        } else {
            Log.d(TAG, "Streaming execution of ${plan.others.size} scrapers for $mediaType:$tmdbId")
        }

        // JS providers do not depend on DEX extractor registration. Let them
        // return results while CloudStream's shared extractors are warming up.
        // Full/manual search must not disappear behind a successful preferred provider.
        val providers = if (preferredPluginOnly) plan.others else
            (listOfNotNull(preferred) + plan.others + enabledList).distinctBy { it.id }
        val dex = providers.filter { it.type == RepositoryType.EXTERNAL_DEX }
        val js = providers.filter { it.type != RepositoryType.EXTERNAL_DEX }
        launchPluginScrapers(js, tmdbId, mediaType, season, episode, onResult = { scraper, results ->
            send(scraper to results)
        })
        if (dex.isNotEmpty()) {
            val identity = async(Dispatchers.IO) { externalExtensionRunner.warmIdentity(tmdbId, mediaType) }
            val preloadAt = android.os.SystemClock.elapsedRealtime()
            try {
                preloadDexExtractors(dex)
                Log.d(TAG, "DEX preload ${android.os.SystemClock.elapsedRealtime() - preloadAt}ms")
                // Metadata is a priority hint only; never drop general compatible providers.
                val route = cloudStreamRoute(mediaType, externalExtensionRunner.cachedIdentity(tmdbId, mediaType)
                    ?: withTimeoutOrNull(250L) { identity.await() })
                val ordered = cloudStreamPriorityOrder(dex) {
                    cloudStreamSpecialist(route, it.name, it.description, externalExtensionRunner.providerProfile(it.id))
                }
                launchPluginScrapers(
                    ordered.sortedBy { if (it.id == preferred?.id) 0 else 1 }, tmdbId, mediaType, season, episode,
                    onPartial = { scraper, results -> trySend(scraper to results); Unit },
                    onResult = { scraper, results -> send(scraper to results) }
                ).joinAll()
            } finally {
                identity.cancel()
            }
        }
    }

    private suspend fun preloadDexExtractors(scrapers: List<ScraperInfo>) {
        if (scrapers.none { it.type == RepositoryType.EXTERNAL_DEX }) return
        val allDexIds = (scrapers.map { it.id } + this.scrapers.first()
            .filter { it.type == RepositoryType.EXTERNAL_DEX }.map { it.id }).distinct()
        if (allDexIds.isEmpty()) return
        withContext(pluginDispatcher) {
            externalExtensionLoader.ensureExtractorsLoaded(allDexIds)
        }
    }

    private fun CoroutineScope.launchPluginScrapers(
        scrapers: List<ScraperInfo>,
        tmdbId: String,
        mediaType: String,
        season: Int?,
        episode: Int?,
        onPartial: (ScraperInfo, List<LocalScraperResult>) -> Unit = { _, _ -> },
        onResult: suspend (ScraperInfo, List<LocalScraperResult>) -> Unit
    ): List<kotlinx.coroutines.Job> {
        return scrapers.map { scraper ->
            launch(scraperOrchestrationDispatcher) {
                try {
                    val results = executeScraperWithSingleFlight(scraper, tmdbId, mediaType, season, episode) {
                        onPartial(scraper, it)
                    }
                    if (results.isNotEmpty()) onResult(scraper, results)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Scraper ${scraper.name} failed in streaming: ${e.message}")
                }
            }
        }
    }
    
    /**
     * Execute a single scraper with single-flight deduplication
     */
    private suspend fun executeScraperWithSingleFlight(
        scraper: ScraperInfo,
        tmdbId: String,
        mediaType: String,
        season: Int?,
        episode: Int?,
        retryCancelledOwner: Boolean = true,
        onPartial: (List<LocalScraperResult>) -> Unit = {}
    ): List<LocalScraperResult> {
        val cacheKey = "${scraper.id}:$tmdbId:$mediaType:$season:$episode"
        
        return coroutineScope {
            val partials = CloudStreamPartialReplay<List<LocalScraperResult>>()
            val queuedAt = android.os.SystemClock.elapsedRealtime()
            val result = async(start = CoroutineStart.LAZY) {
                if (scraper.type == RepositoryType.EXTERNAL_DEX) {
                    externalDexSlots.withPermit {
                        scraperSemaphore.withPermit {
                            Log.d(TAG, "DEX queue ${scraper.name}: ${android.os.SystemClock.elapsedRealtime() - queuedAt}ms")
                            val firstPartial = java.util.concurrent.atomic.AtomicBoolean(false)
                            executeExternalDexScraper(scraper, tmdbId, mediaType, season, episode) { snapshot ->
                                if (firstPartial.compareAndSet(false, true)) {
                                    Log.d(TAG, "DEX first partial ${scraper.name}: ${android.os.SystemClock.elapsedRealtime() - queuedAt}ms")
                                }
                                partials.publish(snapshot)
                            }
                        }
                    }
                } else {
                    scraperSemaphore.withPermit {
                        executeScraper(scraper, tmdbId, mediaType, season, episode)
                    }
                }
            }
            val candidate = ScraperFlight(result, partials)
            val existing = inFlightScrapers.putIfAbsent(cacheKey, candidate)
            val shared = existing ?: candidate
            if (existing != null) result.cancel()
            // Reuse the same request, but replay and forward its partial results to
            // the foreground collector even if a prefetch started it first.
            val unsubscribe = if (scraper.type == RepositoryType.EXTERNAL_DEX)
                shared.partials.subscribe(onPartial) else null
            try {
                shared.result.await()
            } catch (e: CancellationException) {
                // Respect cancellation from our caller. A different search that
                // owned the shared request may have been cancelled independently.
                currentCoroutineContext().ensureActive()
                if (existing != null && retryCancelledOwner) {
                    inFlightScrapers.remove(cacheKey, existing)
                    executeScraperWithSingleFlight(scraper, tmdbId, mediaType, season, episode, false, onPartial)
                } else emptyList()
            } catch (e: Exception) {
                Log.e(TAG, "Scraper ${scraper.name} failed: ${e.message}")
                emptyList()
            } finally {
                unsubscribe?.invoke()
                if (existing == null) inFlightScrapers.remove(cacheKey, candidate)
            }
        }
    }

    /**
     * Execute a single scraper, dispatching by type.
     */
    suspend fun executeScraper(
        scraper: ScraperInfo,
        tmdbId: String,
        mediaType: String,
        season: Int?,
        episode: Int?
    ): List<LocalScraperResult> {
        return when (scraper.type) {
            RepositoryType.EXTERNAL_DEX -> executeExternalDexScraper(scraper, tmdbId, mediaType, season, episode)
            RepositoryType.NUVIO_JS -> executeJsScraper(scraper, tmdbId, mediaType, season, episode)
        }
    }

    private suspend fun executeJsScraper(
        scraper: ScraperInfo,
        tmdbId: String,
        mediaType: String,
        season: Int?,
        episode: Int?
    ): List<LocalScraperResult> {
        return try {
            val code = dataStore.getScraperCode(scraper.id)
            if (code.isNullOrBlank()) {
                Log.w(TAG, "No code found for scraper: ${scraper.name}")
                return emptyList()
            }

            // Debug: confirm which exact JS code is running on-device.
            try {
                val sha = sha256Hex(code)
                val bytes = code.toByteArray(Charsets.UTF_8).size
                val hasHrefliLogs = code.contains("[UHDMovies][Hrefli]", ignoreCase = false) ||
                    code.contains("[Hrefli]", ignoreCase = false)
                Log.d(
                    TAG,
                    "Scraper code loaded: ${scraper.name}(${scraper.id}) bytes=$bytes sha256=${sha.take(12)} hrefliLogs=$hasHrefliLogs"
                )
            } catch (_: Exception) {
                // ignore
            }

            val settings = dataStore.getScraperSettings(scraper.id)
            
            Log.d(TAG, "Executing scraper: ${scraper.name}")
            val results = withTimeoutOrNull(SCRAPER_TIMEOUT_MS) {
                // Run plugin JS on the dedicated low-priority pool so a buggy
                // scraper can't burn cores at the expense of ExoPlayer / UI.
                withContext(pluginDispatcher) {
                    runtime.executePlugin(
                        code = code,
                        tmdbId = tmdbId,
                        mediaType = jsPluginMediaType(mediaType, scraper.supportedTypes, season, episode),
                        season = season,
                        episode = episode,
                        scraperId = scraper.id,
                        scraperSettings = settings
                    )
                }
            }

            if (results == null) {
                Log.w(TAG, "Scraper ${scraper.name} timed out after ${SCRAPER_TIMEOUT_MS}ms")
                return emptyList()
            }

            Log.d(TAG, "Scraper ${scraper.name} returned ${results.size} results")
            results.map { it.copy(provider = scraper.name) }

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to execute scraper ${scraper.name}: ${e.message}", e)
            emptyList()
        }
    }

    private suspend fun executeExternalDexScraper(
        scraper: ScraperInfo,
        tmdbId: String,
        mediaType: String,
        season: Int?,
        episode: Int?,
        onPartial: (List<LocalScraperResult>) -> Unit = {}
    ): List<LocalScraperResult> {
        return try {
            Log.d(TAG, "Executing DEX scraper: ${scraper.name}")
            val results = withTimeoutOrNull(SCRAPER_TIMEOUT_MS) {
                // DEX (.cs3) scrapers run arbitrary Kotlin from external repos.
                // Wrap on the low-priority pool for the same reason as the JS
                // path: keep their CPU footprint out of ExoPlayer's way.
                withContext(pluginDispatcher) {
                    externalExtensionRunner.execute(scraper.id, tmdbId, mediaType, season, episode) { partial ->
                        onPartial(partial.map { it.copy(provider = scraper.name) })
                    }
                }
            }
            if (results == null) {
                Log.w(TAG, "DEX scraper ${scraper.name} timed out after ${SCRAPER_TIMEOUT_MS}ms")
                return emptyList()
            }
            Log.d(TAG, "DEX scraper ${scraper.name} returned ${results.size} results")
            results.map { it.copy(provider = scraper.name) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to execute DEX scraper ${scraper.name}: ${e.message}", e)
            emptyList()
        }
    }
    
    /**
     * Test a scraper with sample data, returning results along with diagnostic steps.
     */
    suspend fun testScraper(scraperId: String): Result<Pair<List<LocalScraperResult>, TestDiagnostics>> {
        val diagnostics = TestDiagnostics()
        val scraper = dataStore.scrapers.first().find { it.id == scraperId }
        if (scraper == null) {
            diagnostics.addStep("Scraper '$scraperId' not found in datastore")
            return Result.failure(Exception("Scraper not found"))
        }

        diagnostics.addStep("Scraper: ${scraper.name} (type=${scraper.type})")

        // Use a popular movie for testing (The Matrix - 603)
        val testTmdbId = "603"
        val testMediaType = if (scraper.supportsType("movie")) "movie" else "series"
        diagnostics.addStep("Test: TMDB $testTmdbId ($testMediaType)")

        // Preload extractors from ALL .cs3 files in the same repo(s)
        if (scraper.type == RepositoryType.EXTERNAL_DEX) {
            val allDexIds = dataStore.scrapers.first()
                .filter { it.type == RepositoryType.EXTERNAL_DEX }
                .map { it.id }
            withContext(Dispatchers.IO) {
                externalExtensionLoader.ensureExtractorsLoaded(allDexIds, diagnostics)
            }
        }

        val testSeason = if (testMediaType == "movie") null else 1
        val testEpisode = if (testMediaType == "movie") null else 1

        return try {
            val results = when (scraper.type) {
                RepositoryType.EXTERNAL_DEX -> {
                    externalExtensionRunner.executeWithDiagnostics(
                        scraper.id, testTmdbId, testMediaType, testSeason, testEpisode, diagnostics
                    )
                }
                RepositoryType.NUVIO_JS -> {
                    diagnostics.addStep("Executing JS scraper...")
                    executeScraper(scraper, testTmdbId, testMediaType, testSeason, testEpisode)
                }
            }
            diagnostics.addStep("Result: ${results.size} streams")
            Result.success(results to diagnostics)
        } catch (e: Exception) {
            diagnostics.addStep("Exception: ${e.javaClass.simpleName}: ${e.message}")
            Result.success(emptyList<LocalScraperResult>() to diagnostics)
        }
    }
    
    private suspend fun fetchManifest(url: String): PluginManifest? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", pluginUserAgent)
                .header("Cache-Control", "no-cache")
                .build()
            
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.e(TAG, "Failed to fetch manifest: ${response.code}")
                    return@withContext null
                }

                val body = response.body?.string() ?: return@withContext null
                manifestAdapter.fromJson(body)
            }
            
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching manifest: ${e.message}", e)
            null
        }
    }
    
    private suspend fun downloadJsScrapers(
        repoId: String,
        manifestUrl: String,
        scraperInfos: List<ScraperManifestInfo>
    ) = withContext(Dispatchers.IO) {
        val baseUrl = manifestUrl.substringBeforeLast("/")
        val existingScrapers = dataStore.scrapers.first().toMutableList()
        val existingRepoScrapers = existingScrapers.filter { it.repositoryId == repoId }
        val repoDisabled = existingRepoScrapers.any {
            it.manifestEnabled && !PluginSafety.isVideoEasyScraper(it.id, it.name, it.filename)
        } && existingRepoScrapers.none { it.enabled }
        
        scraperInfos.forEach { info ->
            try {
                val codeUrl = if (info.filename.startsWith("http")) {
                    info.filename
                } else {
                    "$baseUrl/${info.filename}"
                }
                
                // Check response size before downloading
                val headRequest = Request.Builder()
                    .url(codeUrl)
                    .head()
                    .header("Cache-Control", "no-cache")
                    .build()
                
                val contentLength = httpClient.newCall(headRequest).execute().use { headResponse ->
                    headResponse.header("Content-Length")?.toLongOrNull() ?: 0
                }
                
                if (contentLength > MAX_RESPONSE_SIZE) {
                    Log.w(TAG, "Scraper ${info.name} too large: $contentLength bytes")
                    return@forEach
                }
                
                // Download code
                val codeRequest = Request.Builder()
                    .url(codeUrl)
                    .header("User-Agent", pluginUserAgent)
                    .header("Cache-Control", "no-cache")
                    .build()
                
                val code = httpClient.newCall(codeRequest).execute().use { codeResponse ->
                    if (!codeResponse.isSuccessful) {
                        Log.e(TAG, "Failed to download scraper ${info.name}: ${codeResponse.code}")
                        return@forEach
                    }

                    codeResponse.body?.string() ?: return@forEach
                }

                try {
                    val sha = sha256Hex(code)
                    val hasHrefliLogs = code.contains("[UHDMovies][Hrefli]", ignoreCase = false) ||
                        code.contains("[Hrefli]", ignoreCase = false)
                    Log.d(
                        TAG,
                        "Downloaded scraper code: ${info.name}(${info.id}) bytes=${code.toByteArray(Charsets.UTF_8).size} sha256=${sha.take(12)} hrefliLogs=$hasHrefliLogs url=$codeUrl"
                    )
                } catch (_: Exception) {
                    // ignore
                }
                
                // Create scraper info
                val scraperId = "$repoId:${info.id}"
                val existingScraper = existingScrapers.firstOrNull { it.id == scraperId }
                val defaultEnabled = false
                val scraper = ScraperInfo(
                    id = scraperId,
                    repositoryId = repoId,
                    name = info.name,
                    description = info.description ?: "",
                    version = info.version,
                    filename = info.filename,
                    supportedTypes = info.supportedTypes,
                    enabled = existingScraper?.enabled ?: defaultEnabled,
                    manifestEnabled = info.enabled,
                    logo = info.logo,
                    contentLanguage = info.contentLanguage ?: emptyList(),
                    formats = info.formats
                )
                
                // Save code
                dataStore.saveScraperCode(scraperId, code)
                
                // Update scraper list
                existingScrapers.removeAll { it.id == scraperId }
                existingScrapers.add(scraper)
                
                Log.d(TAG, "Downloaded scraper: ${info.name}")
                
            } catch (e: Exception) {
                Log.e(TAG, "Error downloading scraper ${info.name}: ${e.message}", e)
            }
        }
        
        dataStore.saveScrapers(existingScrapers)
    }

    /**
     * Download .cs3 DEX extensions in parallel and register them as scrapers.
     * Uses a semaphore to limit concurrent downloads and avoid overwhelming
     * the network. Scrapers are saved incrementally in batches.
     */
    private suspend fun downloadDexExtensions(
        repoId: String,
        plugins: List<ExternalPluginEntry>
    ): Int = withContext(Dispatchers.IO) {
        val existingScrapers = dataStore.scrapers.first().toMutableList()
        val existingRepoScrapers = existingScrapers.filter { it.repositoryId == repoId }
        val repoDisabled = existingRepoScrapers.any { it.manifestEnabled } &&
            existingRepoScrapers.none { it.enabled }
        val downloadSemaphore = Semaphore(MAX_PARALLEL_DOWNLOADS)
        val newScrapers = java.util.Collections.synchronizedList(mutableListOf<ScraperInfo>())

        // Download all extensions in parallel with limited concurrency
        val jobs = plugins.distinctBy { it.internalName }.map { plugin ->
            async {
                downloadSemaphore.withPermit {
                    try {
                        val scraperId = "$repoId:${plugin.internalName}"

                        val file = externalExtensionLoader.downloadExtension(scraperId, plugin.url)
                        if (file == null) {
                            Log.e(TAG, "Failed to download extension: ${plugin.name}")
                            return@withPermit
                        }
                        externalExtensionLoader.evictCache(scraperId)

                        val supportedTypes = plugin.tvTypes
                            ?.mapNotNull { tvTypeFromString(it) }
                            ?.map { it.toNuvioType() }
                            ?.distinct()
                            ?.ifEmpty { listOf("movie", "tv") }
                            ?: listOf("movie", "tv")

                        val scraper = ScraperInfo(
                            id = scraperId,
                            repositoryId = repoId,
                            name = plugin.name,
                            description = plugin.description ?: "",
                            version = plugin.version.toString(),
                            filename = plugin.url,
                            supportedTypes = supportedTypes,
                            enabled = existingScrapers.firstOrNull { it.id == scraperId }?.enabled ?: !repoDisabled,
                            manifestEnabled = plugin.status == 1,
                            logo = plugin.iconUrl,
                            contentLanguage = emptyList(),
                            formats = null,
                            type = RepositoryType.EXTERNAL_DEX
                        )

                        newScrapers.add(scraper)
                        Log.d(TAG, "Downloaded DEX extension: ${plugin.name} (${file.length()} bytes)")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        Log.e(TAG, "Error downloading extension ${plugin.name}: ${e.message}", e)
                    }
                }
            }
        }

        jobs.awaitAll()

        // Merge new scrapers into existing list
        val newScraperIds = newScrapers.map { it.id }.toSet()
        existingScrapers.removeAll { it.id in newScraperIds }
        existingScrapers.addAll(newScrapers)
        dataStore.saveScrapers(existingScrapers)

        Log.d(TAG, "Downloaded ${newScrapers.size}/${plugins.size} extensions for repo $repoId")
        newScrapers.size
    }

    companion object {
        private const val MAX_PARALLEL_DOWNLOADS = 10
        private const val STARTUP_REFRESH_MIN_AGE_MS = 6 * 60 * 60 * 1000L
    }
}
