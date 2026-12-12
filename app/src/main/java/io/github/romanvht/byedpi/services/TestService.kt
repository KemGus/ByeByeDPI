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
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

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
            var resumeMode: Mode? = null
            var activeCommand = ""
            val strategies = mutableListOf<StrategyResult>()
            val fullTested = mutableSetOf<String>()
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
                activeCommand = getPreferences().getCmdArgs().trim()
                resumeMode = if (appStatus.first == AppStatus.Running) appStatus.second else null
                ServiceManager.waitStop()
                val networkReady = waitForPhysicalNetwork()
                if (!networkReady) {
                    decide(DecisionKind.Skip, "Physical network was slow to settle after stopping the service",
                        "Continuing after the timeout; early measurements may be less reliable")
                }
                delay(500)

                val network = withContext(Dispatchers.IO) { NetworkProfileUtils.currentNetwork(this@TestService) }
                val corpusHash = withContext(Dispatchers.IO) { NetworkProfileUtils.activeCorpusHash(this@TestService) }
                val book = withContext(Dispatchers.IO) { NetworkProfileUtils.load(this@TestService) }
                val known = book.scores(network.key, corpusHash)
                val knownDead = book.deadSites(network.key, System.currentTimeMillis())
                    .filter { StrategyPlanner.priority(it) < 4 }.toSet()
                val candidateCommands = if (activeCommand.isNotEmpty() && activeCommand !in options.commands) {
                    options.commands + activeCommand
                } else options.commands
                val ordered = StrategyPlanner.order(candidateCommands, known)
                val fullZeroes = book.fullZeroes(network.key, corpusHash)
                val commands = ordered.filter { it !in fullZeroes || it == activeCommand }.shuffled()
                val proven = commands.count { (known[it] ?: 0) > 0 }
                decide(DecisionKind.Run, "Test started on ${network.label}",
                    "${commands.size} strategies, network id ${network.key}, ${known.size} already scored here")
                decide(DecisionKind.Order, "Random order: $proven proven, ${commands.size - proven} untested or uncertain, ${fullZeroes.size} recent known-zero skipped",
                    commands.take(3).mapIndexed { i, c -> "${i + 1}. ${known[c]?.let { "$it%" } ?: "new"}  $c" }.joinToString("\n"))
                strategies.addAll(commands.map { StrategyResult(command = it) })
                prepared = true
                getPreferences().edit(commit = true) { putBoolean("is_test_running", true) }
                publish(strategies, 0)

                val discoveredSites = withContext(Dispatchers.IO) {
                    GoogleVideoUtils.augmentSites(options.sites, (options.requestTimeout * 1000).toInt().coerceAtMost(3000))
                }
                if (discoveredSites != options.sites) {
                    options = options.copy(sites = discoveredSites)
                    decide(DecisionKind.Run, "Using the GoogleVideo node chosen for this network", discoveredSites.first())
                }
                val controlledSites = ControlledProbeUtils.augmentSites(options.sites)
                if (controlledSites != options.sites) {
                    options = options.copy(sites = controlledSites)
                    decide(DecisionKind.Run, "Using sustained-download probes for the main services",
                        "These probes measure at least 64 KiB through fixed public speed-test servers while keeping the service SNI")
                }
                settings = options

                mutableState.value = state.value.copy(phase = "baseline", status = "Measuring direct access")
                // Sites that already load without any bypass, or that nothing ever got through, say nothing
                // about which strategy is best. Measure them once, then leave them out of the comparison.
                val direct = SiteCheckUtils(null, 0).checkSitesDetailedAsync(
                    sites = options.sites.filter { it !in knownDead },
                    requestsCount = 1,
                    requestTimeout = minOf(options.requestTimeout, 3),
                    concurrentRequests = options.requestLimit.coerceIn(2, 8),
                    fullLog = false,
                )
                val open = direct.filter { it.successCount > 0 }.map { it.site }.toSet()
                val controlledDiagnostics = direct.filter { "#connect=" in it.site }
                    .associate { it.site to "${it.outcome} ${it.bytesRead} bytes in ${it.latencyMs} ms" }
                val validatedControlled = ControlledProbeUtils.removeInvalid(options.sites, open)
                if (validatedControlled.size != options.sites.size) {
                    decide(DecisionKind.Run, "Some controlled probes are not usable on this network",
                        ControlledProbeUtils.validationSummary(open, controlledDiagnostics))
                    options = options.copy(sites = validatedControlled)
                } else if (options.sites.any { "#connect=" in it }) {
                    decide(DecisionKind.Run, "Controlled probe endpoints are reachable",
                        ControlledProbeUtils.validationSummary(open, controlledDiagnostics))
                }
                val usable = StrategyPlanner.informativeSites(options.sites, open, knownDead)
                decide(DecisionKind.Run, "Without any bypass ${open.size} of ${options.sites.size} sites already load",
                    "${knownDead.size} sites are known to be unreachable here. Comparing on ${usable.size} sites: " +
                        "everything blocked plus ${StrategyPlanner.CANARY_SITES} open ones as a sanity check")
                val fullOptions = options.copy(sites = usable)
                suspend fun runStrategy(
                    strategy: StrategyResult,
                    index: Int,
                    run: TestSettings,
                    earlyDrop: Boolean = true,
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
                        runCatching { testConfiguration(this@TestService, strategy.command, run.host, allocateLoopbackPort()) }
                    }.getOrNull()
                    if (configuration == null || !checkStrategy(strategy, strategies, configuration, run, earlyDrop, open)) {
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
                    val latencies = strategy.siteResults.filter { it.successCount > 0 && it.latencyMs > 0 }
                        .map { it.latencyMs }.sorted()
                    val medianLatency = if (latencies.isEmpty()) 0L else latencies[latencies.size / 2]
                    withContext(Dispatchers.IO) {
                        NetworkProfileUtils.record(this@TestService, network, strategy.command, strategy.measuredPercentage, full, medianLatency)
                    }
                    decide(DecisionKind.Result, "${strategy.measuredPercentage}%  (${strategy.successCount}/${strategy.totalRequests})  $title".trim(), strategy.command)
                }


                fun mergeRepeatedResults(firstResults: Map<String, SiteResult>, secondResults: Map<String, SiteResult>): List<SiteResult> {
                    return (secondResults.keys + firstResults.keys).distinct().map { site ->
                        val first = firstResults[site]
                        val second = secondResults[site]
                        val successes = (first?.successCount ?: 0) + (second?.successCount ?: 0)
                        val totals = (first?.totalCount ?: 0) + (second?.totalCount ?: 0)
                        val latencies = listOfNotNull(first?.latencyMs, second?.latencyMs).filter { it > 0 }
                        SiteResult(
                            site = site,
                            successCount = successes,
                            totalCount = totals,
                            outcome = when {
                                successes == totals && totals > 0 -> when {
                                    first?.outcome == ProbeOutcome.HTTP_REACHABLE.name || second?.outcome == ProbeOutcome.HTTP_REACHABLE.name -> ProbeOutcome.HTTP_REACHABLE.name
                                    else -> ProbeOutcome.SUCCESS.name
                                }
                                successes > 0 -> ProbeOutcome.PARTIAL.name
                                else -> second?.outcome ?: first?.outcome
                            },
                            latencyMs = latencies.minOrNull() ?: 0L,
                            bytesRead = maxOf(first?.bytesRead ?: 0L, second?.bytesRead ?: 0L),
                            canary = first?.canary ?: second?.canary ?: false,
                        )
                    }
                }

                // One run can be lucky or unlucky: measure again and keep the average.
                suspend fun confirm(strategy: StrategyResult) {
                    val firstPercent = strategy.measuredPercentage
                    val firstResults = strategy.siteResults.associate { it.site to it }
                    strategy.isCompleted = false
                    strategy.currentProgress = 0
                    strategy.successCount = 0
                    strategy.siteResults.clear()
                    runStrategy(strategy, strategies.indexOf(strategy), fullOptions, earlyDrop = false)
                    val secondPercent = strategy.measuredPercentage
                    val merged = mergeRepeatedResults(firstResults, strategy.siteResults.associate { it.site to it })
                    strategy.siteResults.clear()
                    strategy.siteResults.addAll(merged)
                    strategy.successCount = merged.sumOf { it.successCount }
                    strategy.totalRequests = merged.sumOf { it.totalCount }
                    strategy.note = "two validation passes: $firstPercent% and $secondPercent%"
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

                suspend fun recheckQuick(strategy: StrategyResult) {
                    val firstPercent = strategy.measuredPercentage
                    val firstResults = strategy.siteResults.associate { it.site to it }
                    strategy.stage = "quick recheck"
                    runStrategy(strategy, strategies.indexOf(strategy), quickOptions, earlyDrop = false)
                    val secondPercent = strategy.measuredPercentage
                    val merged = mergeRepeatedResults(firstResults, strategy.siteResults.associate { it.site to it })
                    strategy.siteResults.clear()
                    strategy.siteResults.addAll(merged)
                    strategy.successCount = merged.sumOf { it.successCount }
                    strategy.totalRequests = merged.sumOf { it.totalCount }
                    strategy.note = "two quick passes: $firstPercent% and $secondPercent%"
                    publish(strategies)
                    saveResults(strategies)
                    settle(strategy, "pooled quick passes: $firstPercent% and $secondPercent%", full = false)
                    quickScores[strategy.command] = strategy.measuredPercentage
                }

                suspend fun validateFinalist(strategy: StrategyResult, title: String) {
                    strategy.stage = "full"
                    runStrategy(strategy, strategies.indexOf(strategy), fullOptions, earlyDrop = false)
                    settle(strategy, title, full = true)
                    fullTested.add(strategy.command)
                    val validated = fullTested.mapNotNull { cmd -> strategies.firstOrNull { it.command == cmd } }
                    bestFullPercentage = validated.maxOfOrNull { it.measuredPercentage } ?: 0
                    mutableState.value = state.value.copy(
                        bestCommand = validated.maxByOrNull { it.measuredPercentage }?.command,
                        bestPercentage = bestFullPercentage,
                    )
                }

                for ((index, strategy) in strategies.toList().withIndex()) {
                    strategy.stage = "quick"
                    runStrategy(strategy, index, quickOptions, earlyDrop = false)
                    settle(strategy, "quick screen", full = false)
                    quickTested.add(strategy.command)
                    quickScores[strategy.command] = strategy.measuredPercentage
                    if (strategy.measuredPercentage >= 75 && strategy.measuredPercentage >= bestFullPercentage + 10) {
                        decide(DecisionKind.Order, "Checking a strong quick-screen leader now",
                            "${strategy.measuredPercentage}% quick; validating before the rest of the list")
                        validateFinalist(strategy, "early full validation")
                    }
                }

                fun quickScores() = quickScores.toMap()

                val rechecks = strategies.filter {
                    it.command in quickTested && it.command !in fullTested && it.measuredPercentage < 50
                }.shuffled().take(8)
                if (rechecks.isNotEmpty()) {
                    mutableState.value = state.value.copy(phase = "quick", status = "Rechecking low quick-screen results")
                    decide(DecisionKind.Order, "Rechecking ${rechecks.size} low quick-screen results",
                        "Quick-screen false negatives are costlier than false positives: anything that recovers can still be fully validated")
                    for (strategy in rechecks) {
                        recheckQuick(strategy)
                    }
                }

                if (getPreferences().getBoolean("byedpi_proxytest_adaptive", true)) {
                    mutableState.value = state.value.copy(phase = "adaptive", status = "Improving quick-screen winners")
                    var best = quickScores().values.maxOrNull() ?: 0
                    for (round in 1..2) {
                        if (best >= 100) break
                        val scores = quickScores()
                        var seeds = StrategyPlanner.seeds(scores, 2)
                        if (seeds.isEmpty()) {
                            seeds = listOfNotNull(withContext(Dispatchers.IO) { NetworkProfileUtils.load(this@TestService).best(network.key, corpusHash) })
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
                            runStrategy(strategy, strategies.lastIndex, quickOptions, earlyDrop = false)
                            quickTested.add(command)
                            val score = strategy.measuredPercentage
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
                val pinnedCommands = listOf(activeCommand, book.fullWinners(network.key, corpusHash).firstOrNull().orEmpty())
                    .filter { it.isNotEmpty() }
                    .distinct()
                val pinned = pinnedCommands.mapNotNull { command -> strategies.firstOrNull { it.command == command } }
                val promotions = (pinned + ranked)
                    .distinctBy { it.command }
                    .take(StrategyPlanner.promoteCount(commands.size))
                if (promotions.isEmpty()) {
                    decide(DecisionKind.Stop, "No strategy passed the quick screen", "Full validation would only repeat zeroes on more sites")
                } else {
                    mutableState.value = state.value.copy(phase = "full", status = "Full validation of ${promotions.size} finalists")
                    decide(DecisionKind.Order, "Full validation: ${promotions.size} finalists",
                        promotions.joinToString("\n") { "${quickScores[it.command] ?: it.measuredPercentage}% quick  ${it.command}" })
                    for (strategy in promotions.filter { it.command !in fullTested }) {
                        validateFinalist(strategy, "full validation")
                    }
                }

                val strongest = strategies.filter { it.command in fullTested }
                    .maxByOrNull { it.measuredPercentage }
                if (strongest != null && strongest.measuredPercentage >= HOLD_PERCENT) {
                    decide(DecisionKind.Order, "Confirming the strongest strategy",
                        "${strongest.measuredPercentage}% in the first full pass; measuring it once more")
                    confirm(strongest)
                    val validated = fullTested.mapNotNull { cmd -> strategies.firstOrNull { it.command == cmd } }
                    bestFullPercentage = validated.maxOfOrNull { it.measuredPercentage } ?: 0
                    mutableState.value = state.value.copy(
                        bestCommand = validated.maxByOrNull { it.measuredPercentage }?.command,
                        bestPercentage = bestFullPercentage,
                    )
                }

                val fullSiteResults = strategies.filter { it.command in fullTested }
                    .map { strategy -> strategy.siteResults.associate { it.site to it.successCount } }
                val deadNow = StrategyPlanner.deadSites(fullSiteResults)
                    .filter { StrategyPlanner.priority(it) < 4 }
                if (deadNow.isNotEmpty()) {
                    withContext(Dispatchers.IO) { NetworkProfileUtils.markDead(this@TestService, network, deadNow) }
                    decide(DecisionKind.Skip, "Ignoring ${deadNow.size} sites nothing could reach", deadNow.sorted().joinToString("\n"))
                }

                fun fullScores() = strategies.filter { it.command in fullTested }.associate { it.command to it.measuredPercentage }
                mutableState.value = state.value.copy(phase = "finished", status = "Finished")
                decide(DecisionKind.Run, "Test finished", "Best result: ${fullScores().values.maxOrNull() ?: strategies.maxOfOrNull { it.measuredPercentage } ?: 0}%")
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
                    resumeMode?.let { mode ->
                        try {
                            val freshWinner = strategies.filter { it.command in fullTested && it.measuredPercentage > 0 }
                                .sortedWith(compareByDescending<StrategyResult> { it.measuredPercentage }.thenBy { it.command.length }.thenBy { it.command })
                                .firstOrNull()
                            val activeResult = strategies.firstOrNull { it.command == activeCommand && it.command in fullTested }
                            if (NetworkProfileUtils.applyMode(this@TestService) == ApplyMode.Auto && freshWinner != null && freshWinner.command != activeCommand) {
                                val improvement = freshWinner.measuredPercentage - (activeResult?.measuredPercentage ?: 0)
                                if (activeResult == null || improvement >= 5) {
                                    decide(DecisionKind.Switch, "Applying the fresh test winner (${freshWinner.measuredPercentage}%)", freshWinner.command)
                                    NetworkProfileUtils.apply(this@TestService, freshWinner.command)
                                } else {
                                    decide(DecisionKind.Skip, "Keeping the active strategy: the fresh winner is only $improvement points better", activeCommand)
                                }
                            }
                            ServiceManager.start(this@TestService, mode)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to restore the proxy service after testing", e)
                        }
                    }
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
        canaries: Set<String> = emptySet(),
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
                    strategy.totalRequests = settings.sites.size * settings.requestsCount
                    SiteCheckUtils(host, configuration.port).checkSitesDetailedAsync(
                        sites = settings.sites,
                        requestsCount = settings.requestsCount,
                        requestTimeout = settings.requestTimeout,
                        concurrentRequests = settings.requestLimit.coerceIn(2, 12),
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
                                    canary = probe.site in canaries,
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


    private suspend fun waitForPhysicalNetwork(timeoutMs: Long = 5_000): Boolean {
        val manager = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            val capabilities = manager.activeNetwork?.let { manager.getNetworkCapabilities(it) }
            if (capabilities != null &&
                capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            ) {
                return true
            }
            delay(200)
        }
        return false
    }

    private suspend fun startEngine(configuration: Configuration): NativeEngine = engineMutex.withLock {
        if (state.value.isStopping) throw CancellationException("Proxy test stopped")
        engine?.let {
            runCatching { it.stop() }
            engine = null
        }
        val current = NativeEngine(applicationContext, Mode.Proxy, foreground = false)
        engine = current
        try {
            current.start(configuration)
            val connectHost = when (configuration.host) {
                "0.0.0.0" -> "127.0.0.1"
                "::", "[::]" -> "::1"
                else -> configuration.host
            }
            if (!awaitSocks5Ready(connectHost, configuration.port)) {
                throw IOException("Proxy socket did not become ready on $connectHost:${configuration.port}")
            }
        } catch (e: Exception) {
            runCatching { current.stop() }
            engine = null
            throw e
        }
        current
    }

    private fun allocateLoopbackPort(): Int =
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private suspend fun awaitSocks5Ready(host: String, port: Int, timeoutMs: Long = 3_000): Boolean = withContext(Dispatchers.IO) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), 250)
                    socket.soTimeout = 250
                    socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
                    socket.getOutputStream().flush()
                    val response = ByteArray(2)
                    val first = socket.inputStream.read(response, 0, 1)
                    val second = socket.inputStream.read(response, 1, 1)
                    if (first == 1 && second == 1 && response[0].toInt() == 0x05 && response[1].toInt() == 0x00) {
                        return@withContext true
                    }
                }
            } catch (_: Exception) {
            }
            delay(100)
        }
        false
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
