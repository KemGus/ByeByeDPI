package io.github.romanvht.byedpi.services

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.AtomicFile
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.TestActivity
import io.github.romanvht.byedpi.data.*
import io.github.romanvht.byedpi.strategy.DecisionKind
import io.github.romanvht.byedpi.strategy.StrategyMutator
import io.github.romanvht.byedpi.strategy.StrategyPlanner
import io.github.romanvht.byedpi.utility.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class TestService : Service() {

    companion object {
        private const val TAG = "TestService"
        private const val CHANNEL = "Proxy test"
        private const val RESULTS_FILE = "proxy_test_results.json"
        private const val NOTIFICATION_ID = 4
        private const val ADAPTIVE_ROUNDS = 3
        private const val ADAPTIVE_SEEDS = 3
        private const val ADAPTIVE_CANDIDATES = 3
        private const val QUICK_WINNERS = 3
        private const val GOOD_ENOUGH = 50
        private const val HOLD_PERCENT = 80
        private val mutableState = MutableStateFlow(TestState())
        private val resultsLock = Any()
        val state: StateFlow<TestState> = mutableState.asStateFlow()
        val isRunning: Boolean
            get() = state.value.isRunning

        fun start(context: Context) {
            if (isRunning) return
            ServiceManager.refresh(context)
            val previous = state.value
            mutableState.value = previous.copy(
                runId = previous.runId + 1,
                isRunning = true,
                isStopping = false,
                currentStrategy = 0,
                failed = false,
                wasInterrupted = false,
            )
            try {
                ContextCompat.startForegroundService(context, Intent(context, TestService::class.java).setAction(START_ACTION))
            } catch (e: Exception) {
                mutableState.value = previous.copy(failed = true)
                Log.e(TAG, "Failed to start proxy tests", e)
            }
        }

        fun stop() {
            if (!isRunning) return
            mutableState.value = state.value.copy(isStopping = true)
        }

        suspend fun awaitStopped() {
            state.first { !it.isRunning }
        }

        suspend fun loadResults(context: Context) {
            val previous = state.value
            if (previous.isLoaded || previous.isRunning) return
            val app = context.applicationContext
            val loaded = withContext(Dispatchers.IO) {
                val results = try {
                    synchronized(resultsLock) {
                        AtomicFile(File(app.filesDir, RESULTS_FILE)).openRead().bufferedReader().use { reader ->
                            val type = object : TypeToken<List<StrategyResult>>() {}.type
                            Gson().fromJson<List<StrategyResult>>(reader, type) ?: emptyList()
                        }
                    }
                } catch (_: Exception) {
                    emptyList()
                }
                previous.copy(
                    isLoaded = true,
                    strategies = results,
                    wasInterrupted = app.getPreferences().getBoolean("is_test_running", false),
                )
            }
            withContext(Dispatchers.Main.immediate) {
                if (mutableState.compareAndSet(previous, loaded)) {
                    app.getPreferences().edit { putBoolean("is_test_running", false) }
                }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gson = Gson()
    private val engineMutex = Mutex()
    private var engine: NativeEngine? = null
    private var testJob: Job? = null
    private var lastStartId = 0
    private var destroyed = false
    private var notifiedStrategy = -1
    private var notifiedCompleted = -1

    override fun onCreate() {
        super.onCreate()
        registerNotificationChannel(this, CHANNEL, R.string.title_test)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            START_ACTION -> {
                try {
                    startForeground()
                    if (!isRunning) {
                        @Suppress("DEPRECATION")
                        stopForeground(true)
                        stopSelfResult(startId)
                    } else if (testJob == null) {
                        startTesting()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to show proxy test notification", e)
                    if (testJob == null) {
                        mutableState.value = state.value.copy(isRunning = false, isStopping = false, failed = true)
                        stopSelfResult(startId)
                    } else {
                        stop()
                    }
                }
            }
            STOP_ACTION -> {
                stop()
                if (testJob == null) stopSelfResult(startId)
            }
            else -> if (testJob == null) stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        if (testJob != null) stop()
        scope.cancel()
        super.onDestroy()
    }

    private fun startTesting() {
        val previous = state.value.copy(isRunning = false, isStopping = false)
        testJob = scope.launch(start = CoroutineStart.LAZY) {
            val testingJob = coroutineContext.job
            var settings: TestSettings? = null
            var currentStrategy: StrategyResult? = null
            var prepared = false
            var failed = false
            val strategies = mutableListOf<StrategyResult>()
            val stopWatcher = launch {
                try {
                    state.first { it.isStopping }
                    testingJob.cancel()
                } finally {
                    stopEngine()
                }
            }

            try {
                if (state.value.isStopping) {
                    throw CancellationException("Proxy test stopped")
                }
                var options = withContext(Dispatchers.IO) { loadSettings() }
                settings = options
                if (options.sites.isEmpty()) {
                    Toast.makeText(this@TestService, R.string.test_settings_domain_empty, Toast.LENGTH_LONG).show()
                    return@launch
                }
                val discoveredSites = withContext(Dispatchers.IO) {
                    GoogleVideoUtils.augmentSites(options.sites, (options.requestTimeout * 1000).toInt().coerceAtMost(3000))
                }
                if (discoveredSites != options.sites) {
                    options = options.copy(sites = discoveredSites)
                    decide(DecisionKind.Run, "Using the GoogleVideo node chosen for this network", discoveredSites.first())
                }
                val network = withContext(Dispatchers.IO) { NetworkProfileUtils.currentNetwork(this@TestService) }
                val book = withContext(Dispatchers.IO) { NetworkProfileUtils.load(this@TestService) }
                val known = book.scores(network.key)
                val knownDead = book.deadSites(network.key, System.currentTimeMillis())
                val ordered = StrategyPlanner.order(options.commands, known)
                val fullZeroes = book.fullZeroes(network.key)
                val commands = ordered.filter { it !in fullZeroes }
                val proven = commands.count { (known[it] ?: 0) > 0 }
                decide(DecisionKind.Run, "Test started on ${network.label}",
                    "${commands.size} strategies, network id ${network.key}, ${known.size} already scored here")
                decide(DecisionKind.Order, "Order: $proven proven first, ${commands.size - proven} untested or uncertain, ${fullZeroes.size} known-zero skipped",
                    commands.take(3).mapIndexed { i, c -> "${i + 1}. ${known[c]?.let { "$it%" } ?: "new"}  $c" }.joinToString("\n"))
                strategies.addAll(commands.map { StrategyResult(command = it) })
                prepared = true
                getPreferences().edit(commit = true) { putBoolean("is_test_running", true) }
                publish(strategies, 0)
                ServiceManager.waitStop()

                mutableState.value = state.value.copy(phase = "baseline", status = "Measuring direct access")
                // Sites that already load without any bypass, or that nothing ever got through, say nothing
                // about which strategy is best. Measure them once, then leave them out of the comparison.
                val direct = SiteCheckUtils(null, 0).checkSitesAsync(
                    sites = options.sites.filter { it !in knownDead },
                    requestsCount = 1,
                    requestTimeout = options.requestTimeout,
                    concurrentRequests = maxOf(options.requestLimit, 50),
                    fullLog = false,
                )
                val open = direct.filter { it.second > 0 }.map { it.first }.toSet()
                val usable = StrategyPlanner.informativeSites(options.sites, open, knownDead)
                decide(DecisionKind.Run, "Without any bypass ${open.size} of ${options.sites.size} sites already load",
                    "${knownDead.size} sites are known to be unreachable here. Comparing on ${usable.size} sites: " +
                        "everything blocked plus ${StrategyPlanner.CANARY_SITES} open ones as a sanity check")
                val fullOptions = options.copy(sites = usable)
                val fullTested = mutableSetOf<String>()
                val streamingProbes = mutableListOf<String>()
                val streamingProbeAttempts = AtomicInteger(0)

                suspend fun runStrategy(
                    strategy: StrategyResult,
                    index: Int,
                    run: TestSettings,
                    earlyDrop: Boolean = true,
                    validateStreaming: Boolean = false,
                ) {
                    ensureActive()
                    currentStrategy = strategy
                    strategy.successCount = 0
                    strategy.currentProgress = 0
                    strategy.siteResults.clear()
                    strategy.isCompleted = false
                    strategy.totalRequests = run.sites.size * run.requestsCount
                    publish(strategies, index + 1)
                    val configuration = withContext(Dispatchers.IO) {
                        runCatching { testConfiguration(this@TestService, strategy.command, run.host, run.port) }
                    }.getOrNull()
                    if (configuration == null || !checkStrategy(strategy, strategies, configuration, run, earlyDrop, validateStreaming, streamingProbes, streamingProbeAttempts)) {
                        if (configuration == null || strategy.siteResults.isEmpty()) resetStrategyResult(strategy, run)
                    }
                    strategy.isCompleted = true
                    publish(strategies)
                    saveResults(strategies)
                    stopEngine()
                    currentStrategy = null
                    delay(run.delaySec * 500L)
                }

                suspend fun settle(strategy: StrategyResult, title: String, full: Boolean = true) {
                    withContext(Dispatchers.IO) {
                        NetworkProfileUtils.record(this@TestService, network, strategy.command, strategy.successPercentage, full)
                    }
                    decide(DecisionKind.Result, "${strategy.successPercentage}%  (${strategy.successCount}/${strategy.totalRequests})  $title".trim(), strategy.command)
                }

                // One run can be lucky or unlucky: measure again and keep the average.
                suspend fun confirm(strategy: StrategyResult) {
                    val firstCount = strategy.successCount
                    val firstPercent = strategy.successPercentage
                    strategy.isCompleted = false
                    strategy.currentProgress = 0
                    strategy.successCount = 0
                    strategy.siteResults.clear()
                    runStrategy(strategy, strategies.indexOf(strategy), fullOptions)
                    val secondPercent = strategy.successPercentage
                    strategy.successCount = StrategyPlanner.average(firstCount, strategy.successCount)
                    strategy.note = "average of two runs: $firstPercent% and $secondPercent%"
                    publish(strategies)
                    saveResults(strategies)
                    settle(strategy, "average of $firstPercent% and $secondPercent%")
                }

                val quickSites = StrategyPlanner.quickSites(options.sites, open, knownDead)
                val quickOptions = options.copy(sites = quickSites, requestsCount = 1, requestTimeout = minOf(options.requestTimeout, 3))
                mutableState.value = state.value.copy(phase = "quick", status = "Quick screen on ${quickSites.size} high-value sites")
                decide(DecisionKind.Run, "Quick screen: ${quickSites.size} high-value sites",
                    "Known-zero full results are skipped. Only strategies that get something through here receive the full ${usable.size}-site validation.")

                val quickTested = mutableSetOf<String>()
                val quickScores = mutableMapOf<String, Int>()
                var bestFullPercentage = 0
                var perfect = false

                suspend fun validateFinalist(strategy: StrategyResult, title: String) {
                    strategy.stage = "full"
                    runStrategy(strategy, strategies.indexOf(strategy), fullOptions, earlyDrop = false, validateStreaming = true)
                    settle(strategy, title, full = true)
                    fullTested.add(strategy.command)
                    val validated = fullTested.mapNotNull { cmd -> strategies.firstOrNull { it.command == cmd } }
                    bestFullPercentage = validated.maxOfOrNull { it.successPercentage } ?: 0
                    mutableState.value = state.value.copy(
                        bestCommand = validated.maxByOrNull { it.successPercentage }?.command,
                        bestPercentage = bestFullPercentage,
                    )
                    if (strategy.successPercentage >= 100) {
                        perfect = true
                        decide(DecisionKind.Stop, "Reached 100% in full validation", strategy.command)
                    }
                }

                for ((index, strategy) in strategies.toList().withIndex()) {
                    strategy.stage = "quick"
                    runStrategy(strategy, index, quickOptions)
                    settle(strategy, "quick screen", full = false)
                    quickTested.add(strategy.command)
                    quickScores[strategy.command] = strategy.successPercentage
                    if (strategy.successPercentage >= 75 && strategy.successPercentage >= bestFullPercentage + 10) {
                        decide(DecisionKind.Order, "Checking a strong quick-screen leader now",
                            "${strategy.successPercentage}% quick; validating before the rest of the list")
                        validateFinalist(strategy, "early full validation")
                        if (perfect) break
                    }
                }

                fun quickScores() = quickScores.toMap()

                if (!perfect && getPreferences().getBoolean("byedpi_proxytest_adaptive", true)) {
                    mutableState.value = state.value.copy(phase = "adaptive", status = "Improving quick-screen winners")
                    var best = quickScores().values.maxOrNull() ?: 0
                    for (round in 1..2) {
                        if (best >= 100) break
                        val scores = quickScores()
                        var seeds = StrategyPlanner.seeds(scores, 2)
                        if (seeds.isEmpty()) {
                            seeds = listOfNotNull(withContext(Dispatchers.IO) { NetworkProfileUtils.load(this@TestService).best(network.key) })
                            if (seeds.isEmpty()) break
                            decide(DecisionKind.Seed, "Round $round: nothing worked in the screen", "Falling back to the saved best for ${network.label}")
                        } else {
                            decide(DecisionKind.Seed, "Round $round: improving the quick-screen leaders",
                                seeds.joinToString("\n") { "${scores[it]}%  $it" })
                        }
                        val excluded = strategies.map { it.command }.toMutableSet()
                        val generated = seeds.flatMap { seed ->
                            StrategyMutator.candidates(seed, 3, kotlin.random.Random(round + seed.hashCode()), excluded).map { seed to it }
                        }.distinctBy { it.second }
                        if (generated.isEmpty()) {
                            decide(DecisionKind.Stop, "Round $round: no new variations left", "Every nearby variation was already tested")
                            break
                        }
                        var improved = false
                        for ((seed, command) in generated) {
                            excluded.add(command)
                            val parent = scores[seed] ?: known[seed] ?: 0
                            decide(DecisionKind.Try, "Trying a variation of a $parent% strategy", "${StrategyMutator.describe(seed, command)}\n$command")
                            val strategy = StrategyResult(command = command, stage = "adaptive")
                            strategies.add(strategy)
                            runStrategy(strategy, strategies.lastIndex, quickOptions)
                            quickTested.add(command)
                            val score = strategy.successPercentage
                            quickScores[command] = score
                            val verdict = when {
                                score > best -> "improved best $best% -> $score%"
                                score > parent -> "better than parent ($parent% -> $score%)"
                                score == 0 -> "failed"
                                else -> "no gain ($parent% -> $score%)"
                            }
                            strategy.note = "generated from $seed: $verdict"
                            settle(strategy, verdict, full = false)
                            if (score > best) {
                                best = score
                                improved = true
                            }
                        }
                        if (!improved) {
                            decide(DecisionKind.Stop, "Round $round found nothing better than $best%", "Moving to full validation")
                            break
                        }
                    }
                }

                val ranked = strategies.filter { (quickScores[it.command] ?: 0) > 0 }
                    .sortedWith(compareByDescending<StrategyResult> { quickScores[it.command] ?: 0 }.thenByDescending { it.successCount })
                val savedWinner = book.fullWinners(network.key).firstOrNull()
                    ?.let { command -> strategies.firstOrNull { it.command == command } }
                val promotions = (ranked + listOfNotNull(savedWinner))
                    .distinctBy { it.command }
                    .take(StrategyPlanner.promoteCount(commands.size))
                if (promotions.isEmpty()) {
                    decide(DecisionKind.Stop, "No strategy passed the quick screen", "Full validation would only repeat zeroes on more sites")
                } else if (!perfect) {
                    mutableState.value = state.value.copy(phase = "full", status = "Full validation of ${promotions.size} finalists")
                    decide(DecisionKind.Order, "Full validation: ${promotions.size} finalists",
                        promotions.joinToString("\n") { "${quickScores[it.command] ?: it.successPercentage}% quick  ${it.command}" })
                    for (strategy in promotions.filter { it.command !in fullTested }) {
                        validateFinalist(strategy, "full validation")
                        if (perfect) break
                    }
                }

                val fullSiteResults = strategies.filter { it.command in fullTested }
                    .map { strategy -> strategy.siteResults.associate { it.site to it.successCount } }
                val deadNow = StrategyPlanner.deadSites(fullSiteResults)
                if (deadNow.isNotEmpty()) {
                    withContext(Dispatchers.IO) { NetworkProfileUtils.markDead(this@TestService, network, deadNow) }
                    decide(DecisionKind.Skip, "Ignoring ${deadNow.size} sites nothing could reach", deadNow.sorted().joinToString("\n"))
                }

                fun fullScores() = strategies.filter { it.command in fullTested }.associate { it.command to it.successPercentage }
                mutableState.value = state.value.copy(phase = "finished", status = "Finished")
                decide(DecisionKind.Run, "Test finished", "Best result: ${fullScores().values.maxOrNull() ?: strategies.maxOfOrNull { it.successPercentage } ?: 0}%")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to run proxy tests", e)
                failed = true
            } finally {
                stopWatcher.cancel()
                withContext(NonCancellable) {
                    mutableState.value = state.value.copy(isStopping = true)
                    settings?.let { options ->
                        currentStrategy?.takeIf { !it.isCompleted }?.let {
                            resetStrategyResult(it, options)
                            it.isCompleted = true
                        }
                    }
                    stopEngine()
                    if (prepared) {
                        try {
                            saveResults(strategies)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to save proxy test results", e)
                            failed = true
                        }
                        getPreferences().edit(commit = true) { putBoolean("is_test_running", false) }
                    }
                    testJob = null
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                    stopSelfResult(lastStartId)
                    mutableState.value = if (prepared) TestState(
                        runId = previous.runId,
                        isLoaded = true,
                        strategies = snapshot(strategies),
                        failed = failed,
                    ) else previous.copy(failed = failed)
                }
            }
        }
        testJob?.start()
    }

    private suspend fun checkStrategy(
        strategy: StrategyResult,
        strategies: List<StrategyResult>,
        configuration: Configuration,
        settings: TestSettings,
        earlyDrop: Boolean,
        validateStreaming: Boolean = false,
        streamingProbes: MutableList<String> = mutableListOf(),
        streamingProbeAttempts: AtomicInteger = AtomicInteger(0),
    ): Boolean {
        return try {
            val current = startEngine(configuration)
            supervisorScope {
                val engineExit = async { current.awaitExit() }
                val hopeless = CompletableDeferred<Boolean>()
                var checked = 0
                val check = async {
                    delay(settings.delaySec * 500L)
                    val host = when (configuration.host) {
                        "0.0.0.0" -> "127.0.0.1"
                        "::", "[::]" -> "::1"
                        else -> configuration.host
                    }
                    if (validateStreaming && streamingProbes.isEmpty() && streamingProbeAttempts.get() < 2) {
                        streamingProbeAttempts.incrementAndGet()
                        streamingProbes.addAll(withContext(Dispatchers.IO) {
                            YouTubeMediaProbeUtils.discover(host, configuration.port, settings.requestTimeout.toInt() * 1000)
                        })
                    }
                    val effectiveSettings = if (streamingProbes.isNotEmpty() && validateStreaming) {
                        settings.copy(sites = streamingProbes + settings.sites)
                    } else settings
                    strategy.totalRequests = effectiveSettings.sites.size * effectiveSettings.requestsCount
                    SiteCheckUtils(host, configuration.port).checkSitesDetailedAsync(
                        sites = effectiveSettings.sites,
                        requestsCount = effectiveSettings.requestsCount,
                        requestTimeout = settings.requestTimeout,
                        concurrentRequests = settings.requestLimit,
                        fullLog = true,
                        onSiteChecked = { probe ->
                            withContext(Dispatchers.Main.immediate) {
                                strategy.currentProgress += probe.totalCount
                                strategy.successCount += probe.successCount
                                strategy.siteResults.add(SiteResult(
                                    probe.site,
                                    probe.successCount,
                                    probe.totalCount,
                                    probe.outcome.name,
                                    probe.latencyMs,
                                    probe.bytesRead,
                                ))
                                publish(strategies)
                                checked++
                                if (earlyDrop && StrategyPlanner.isHopeless(checked, strategy.successCount) && hopeless.complete(false)) {
                                    decide(DecisionKind.Skip, "Dropped early: 0 of the first $checked sites got through", strategy.command)
                                }
                            }
                        }
                    )
                    true
                }
                try {
                    select {
                        engineExit.onAwait { false }
                        check.onAwait { it }
                        hopeless.onAwait { it }
                    }
                } finally {
                    engineExit.cancel()
                    check.cancel()
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (state.value.isStopping) throw CancellationException("Proxy test stopped")
            Log.e(TAG, "Proxy test engine failed", e)
            Toast.makeText(this, getString(R.string.failed_to_start, Sender.Proxy.name), Toast.LENGTH_SHORT).show()
            false
        }
    }

    private suspend fun startEngine(configuration: Configuration): NativeEngine {
        if (state.value.isStopping) throw CancellationException("Proxy test stopped")
        val current = NativeEngine(applicationContext, Mode.Proxy, foreground = false)
        engine = current
        current.start(configuration)
        return current
    }

    private suspend fun stopEngine() = withContext(NonCancellable) {
        engineMutex.withLock {
            val current = engine ?: return@withLock
            var stopFailed = false
            while (true) {
                try {
                    current.stop()
                    engine = null
                    break
                } catch (e: Exception) {
                    if (!stopFailed) Log.e(TAG, "Failed to stop proxy test engine", e)
                    stopFailed = true
                    delay(500)
                }
            }
        }
    }

    private fun loadSettings(): TestSettings {
        val prefs = getPreferences()
        val userCommands = prefs.getBoolean("byedpi_proxytest_usercommands", false)
        val sniValue = prefs.getStringNotNull("byedpi_proxytest_sni", "google.com")
        val content = if (userCommands) prefs.getStringNotNull("byedpi_proxytest_commands", "")
        else assets.open("proxytest_strategies.list").bufferedReader().use { it.readText() }
        val commands = content.replace("{sni}", "\"${sniValue}\"").lines().map { it.trim() }.filter { it.isNotEmpty() }
        val host = prefs.getStringNotNull("byedpi_proxy_ip", "127.0.0.1")
        val port = prefs.getIntStringNotNull("byedpi_proxy_port", 1080)
        val delaySec = prefs.getIntStringNotNull("byedpi_proxytest_delay", 1).coerceAtLeast(0)
        val requestsCount = prefs.getIntStringNotNull("byedpi_proxytest_requests", 1).coerceAtLeast(1)
        val requestTimeout = prefs.getLongStringNotNull("byedpi_proxytest_timeout", 5).coerceAtLeast(1)
        val requestLimit = prefs.getIntStringNotNull("byedpi_proxytest_limit", 20).coerceAtLeast(1)
        DomainListUtils.syncLists(this)
        return TestSettings(DomainListUtils.getActiveDomains(this).toList(), commands, host, port,
            delaySec, requestsCount, requestTimeout, requestLimit)
    }

    private fun decide(kind: DecisionKind, title: String, detail: String = "") =
        DecisionLogUtils.add(this, kind, title, detail)

    private fun resetStrategyResult(strategy: StrategyResult, settings: TestSettings) {
        strategy.successCount = 0
        strategy.currentProgress = 0
        strategy.siteResults.clear()
        strategy.siteResults.addAll(settings.sites.map { SiteResult(it, 0, settings.requestsCount) })
    }

    private fun snapshot(strategies: List<StrategyResult>): List<StrategyResult> =
        strategies.map { it.copy(siteResults = it.siteResults.toMutableList()) }

    private suspend fun saveResults(strategies: List<StrategyResult>) {
        val results = snapshot(strategies)
        withContext(Dispatchers.IO) {
            synchronized(resultsLock) {
                val file = AtomicFile(File(filesDir, RESULTS_FILE))
                val output = file.startWrite()
                try {
                    output.write(gson.toJson(results).toByteArray(Charsets.UTF_8))
                    file.finishWrite(output)
                } catch (e: Exception) {
                    file.failWrite(output)
                    throw e
                }
            }
        }
    }

    private fun publish(strategies: List<StrategyResult>, currentStrategy: Int = state.value.currentStrategy) {
        mutableState.value = state.value.copy(isLoaded = true, strategies = snapshot(strategies), currentStrategy = currentStrategy)
        val completed = strategies.count { it.isCompleted }
        if (!destroyed && (notifiedStrategy != currentStrategy || notifiedCompleted != completed)) {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification())
            notifiedStrategy = currentStrategy
            notifiedCompleted = completed
        }
    }

    private fun notification(): Notification {
        val value = state.value
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.title_test))
            .setContentText(getString(R.string.test_process, value.currentStrategy, value.strategies.size))
            .setProgress(value.strategies.size, value.strategies.count { it.isCompleted }, value.currentStrategy == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, TestActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, getString(R.string.test_stop), PendingIntent.getService(this, 0,
                Intent(this, TestService::class.java).setAction(STOP_ACTION), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    private fun startForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification())
        }
        notifiedStrategy = state.value.currentStrategy
        notifiedCompleted = state.value.strategies.count { it.isCompleted }
    }
}
