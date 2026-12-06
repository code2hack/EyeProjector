package com.code2hack.eyeprojector.directhost

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class ProjectionCommandResult(val exit: Int?, val output: String, val timedOut: Boolean = false)

/** Fixed launch and observation operations, owned and closed by the existing Session. */
internal interface ProjectionLaunchAdapter : Closeable {
    fun launch(displayId: Int, packageName: String, home: Boolean): ProjectionCommandResult
    fun launchOriginal(displayId: Int, packageName: String, home: Boolean, current: () -> Boolean): ProjectionCommandResult =
        if (current()) launch(displayId,packageName,home) else ProjectionCommandResult(null,"")
    fun foreground(displayId: Int): String?
    fun foregroundComponent(displayId: Int): String? = null
}

internal object ProjectionLaunchCommands {
    const val HOME_PACKAGE = "com.code2hack.eyeprojector.directhost"
    const val HOME_COMPONENT = "$HOME_PACKAGE/.ProjectedHomeActivity"

    fun isHome(component: String?): Boolean = component == HOME_COMPONENT ||
        component == "$HOME_PACKAGE/$HOME_PACKAGE.ProjectedHomeActivity"

    fun resolve(packageName: String): List<String> = listOf("/system/bin/cmd", "package", "resolve-activity", "--brief",
        "--user", "current", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-p", packageName)

    /** The brief resolver prints metadata followed by one flattened ComponentName. */
    fun resolvedComponent(result: ProjectionCommandResult, packageName: String): String? {
        if (result.exit != 0 || result.timedOut) return null
        val parts = result.output.lineSequence().map { it.trim() }.filter { '/' in it }.singleOrNull()?.split('/') ?: return null
        if (parts.size != 2 || parts[0] != packageName) return null
        val activity = if (parts[1].startsWith('.')) packageName + parts[1] else parts[1]
        if (!activity.split('.').all { part -> part.isNotEmpty() && Character.isJavaIdentifierStart(part[0]) &&
                part.drop(1).all { Character.isJavaIdentifierPart(it) } }) return null
        return "$packageName/$activity"
    }

    fun launch(displayId: Int, packageName: String, home: Boolean, context: ProjectionContext = ProjectionContext(),
        resolvedComponent: String? = null): List<String> =
        listOf("/system/bin/cmd", "activity", "start-activity", "-W", "--display", displayId.toString(), "-f", "0x10000000") +
            if (home) listOf("--activity-clear-top", "-n", HOME_COMPONENT,
                "--es", ProjectionContext.OWNER_EXTRA, context.ownerEpoch,
                "--es", ProjectionContext.TOKEN_EXTRA, context.projectionToken)
            else listOf("--activity-reset-task-if-needed", "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER", "-p", packageName, "-n", requireNotNull(resolvedComponent))

    /** Pinned NewDisplayCapture prints this before the first video session metadata. */
    fun displayId(log: String): Int? = Regex(
        "(?m)^\\[server] INFO: New display: [0-9]+x[0-9]+/[0-9]+ \\(id=([0-9]+)\\)\\r?$",
    ).find(log)?.groupValues?.get(1)?.toIntOrNull()

    fun launchStatus(result: ProjectionCommandResult): ProjectionLaunchStatus = when {
        result.timedOut || result.output.lineSequence().any { it.trim() == "Status: timeout" } -> ProjectionLaunchStatus.TIMED_OUT
        result.exit == 0 && result.output.lineSequence().any { it.trim() == "Status: ok" } &&
            result.output.lineSequence().none { it.trimStart().startsWith("Error:") || it.contains("Exception") } -> ProjectionLaunchStatus.STARTED
        else -> ProjectionLaunchStatus.FAILED
    }

    fun component(result: ProjectionCommandResult): String? = result.output.lineSequence()
        .map { it.trim() }.firstOrNull { it.startsWith("Activity: ") }?.removePrefix("Activity: ")

    /** Android's activities dump lists each display separately, in top-to-bottom task order. */
    fun foreground(dump: String, displayId: Int): String? =
        foregroundComponent(dump, displayId)?.substringBefore('/')

    fun foregroundComponent(dump: String, displayId: Int): String? {
        var currentDisplay: Int? = null
        var resumedSection = false
        val display = Regex("^\\s*Display #([0-9]+) \\(activities from top to bottom\\):.*$")
        val resumed = Regex("^\\s*Resumed: ActivityRecord\\{[^}]* u[0-9]+ ([^ /]+/[^ }]+).*$")
        for (line in dump.lineSequence()) {
            display.matchEntire(line)?.let { currentDisplay = it.groupValues[1].toIntOrNull(); resumedSection = false }
            if (line.trim() == "Resumed activities in task display areas (from top to bottom):") resumedSection = true
            if (currentDisplay == displayId && resumedSection) resumed.matchEntire(line)?.let { return it.groupValues[1] }
        }
        return null
    }
}

/** Serializes app/Home requests without holding Session output, scale or control locks. */
internal class ProjectedAppLaunch(
    generation: String,
    private val adapter: ProjectionLaunchAdapter,
    context: ProjectionContext = ProjectionContext(),
    private val beforeLaunch: () -> Unit,
) : Closeable {
    private val closed = AtomicBoolean()
    private val admission = Any()
    private val release = OwnedRelease()
    private val state = AtomicReference(ProjectionDisplayState(generation = generation, context = context))
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var foregroundIsHome = false

    fun initialize(displayId: Int, openHome: Boolean = true) = synchronized(admission) {
        if (closed.get()) return@synchronized
        val previous = state.get()
        if (previous.displayId != null) return@synchronized
        state.set(previous.copy(displayId = displayId, status = ProjectionLaunchStatus.READY))
        if (openHome) executor.execute { execute(0, ProjectionLaunchCommands.HOME_PACKAGE, true) }
    }

    fun home(commitOriginal: (() -> Boolean)? = null, currentOriginal: (() -> Boolean)? = null) = synchronized(admission) {
        if (!closed.get()) executor.execute { execute(0, ProjectionLaunchCommands.HOME_PACKAGE, true, commitOriginal,currentOriginal) }
    }

    /** Decide against this display's real foreground, serialized with app/Home launches. */
    fun contextualHome(commitOriginal: (() -> Boolean)? = null, currentOriginal: (() -> Boolean)? = null) = synchronized(admission) {
        if (closed.get()) return@synchronized
        executor.execute {
            val display = state.get().displayId ?: return@execute
            if (closed.get()) return@execute
            val component = runCatching { adapter.foregroundComponent(display) }.getOrNull()
            if (closed.get()) return@execute
            if (ProjectionLaunchCommands.isHome(component)) {
                if (commitOriginal != null) { if (!commitOriginal()) return@execute } else beforeLaunch()
            } else execute(0, ProjectionLaunchCommands.HOME_PACKAGE, true, commitOriginal,currentOriginal)
        }
    }

    /** Passive query on the launch lane. The caller retains its input turn and applies the result. */
    fun observeGrid(): Boolean? {
        val future = synchronized(admission) {
            val display = state.get().displayId ?: return null
            if (closed.get()) return null
            executor.submit<Boolean> {
                ProjectionLaunchCommands.isHome(runCatching { adapter.foregroundComponent(display) }.getOrNull())
            }
        }
        return try {
            future.get(12, TimeUnit.SECONDS).takeUnless { closed.get() }
        } catch (_: TimeoutException) {
            future.cancel(true)
            null
        } catch (_: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        }
    }

    fun launch(requestId: Long, packageName: String, commitOriginal: (() -> Boolean)? = null,
        currentOriginal: (() -> Boolean)? = null): ProjectionDisplayState {
        val future = synchronized(admission) {
            if (closed.get()) return unavailable(requestId, packageName)
            executor.submit<ProjectionDisplayState> { execute(requestId, packageName, false, commitOriginal,currentOriginal) }
        }
        return await(future, requestId, packageName)
    }

    fun snapshot(observe: Boolean = false): ProjectionDisplayState {
        if (!observe || closed.get() || state.get().displayId == null) return state.get()
        val future = synchronized(admission) {
            if (closed.get()) return state.get()
            executor.submit<ProjectionDisplayState> {
                val previous = state.get()
                val component = adapter.foregroundComponent(previous.displayId!!)
                foregroundIsHome = ProjectionLaunchCommands.isHome(component)
                val foreground = component?.substringBefore('/') ?: adapter.foreground(previous.displayId!!)
                state.updateAndGet { current -> if (closed.get()) current else previous.copy(foregroundPackage = foreground) }
                state.get()
            }
        }
        return await(future, state.get().requestId, state.get().requestedPackage.orEmpty())
    }

    fun currentModePackage(): String? {
        val observed = snapshot(observe=true)
        return if (foregroundIsHome) null else observed.foregroundPackage
    }

    private fun execute(requestId: Long, packageName: String, home: Boolean,
        commitOriginal: (() -> Boolean)? = null, currentOriginal: (() -> Boolean)? = null): ProjectionDisplayState {
        val display = state.get().displayId
        if (closed.get() || display == null) return unavailable(requestId, packageName)
        val result = try {
            if (commitOriginal != null) { if (!commitOriginal()) return unavailable(requestId, packageName) } else beforeLaunch()
            if (closed.get() || Thread.currentThread().isInterrupted) return unavailable(requestId, packageName)
            adapter.launchOriginal(display,packageName,home) {
                !closed.get()&&!Thread.currentThread().isInterrupted&&currentOriginal?.invoke()!=false
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return unavailable(requestId, packageName)
        } catch (_: Exception) { ProjectionCommandResult(null, "") }
        val foreground = if (!closed.get()) runCatching { adapter.foreground(display) }.getOrNull() else null
        state.updateAndGet { current -> if (closed.get()) current else current.copy(requestId = requestId, requestedPackage = packageName,
            status = ProjectionLaunchCommands.launchStatus(result), commandExit = result.exit,
            launchedComponent = ProjectionLaunchCommands.component(result), foregroundPackage = foreground) }
        return if (closed.get()) unavailable(requestId, packageName) else state.get()
    }

    private fun unavailable(requestId: Long, packageName: String) = state.get().copy(
        requestId = requestId, requestedPackage = packageName,
        status = if (closed.get()) ProjectionLaunchStatus.CLOSED else ProjectionLaunchStatus.UNAVAILABLE,
        commandExit = null, launchedComponent = null, foregroundPackage = null)

    private fun await(future: Future<ProjectionDisplayState>, requestId: Long, packageName: String): ProjectionDisplayState = try {
        future.get(12, TimeUnit.SECONDS)
    } catch (_: TimeoutException) {
        future.cancel(true)
        unavailable(requestId, packageName).copy(status = ProjectionLaunchStatus.TIMED_OUT)
    } catch (_: InterruptedException) {
        future.cancel(true)
        Thread.currentThread().interrupt()
        unavailable(requestId, packageName)
    } catch (_: Exception) { unavailable(requestId, packageName) }

    override fun close() {
        synchronized(admission) {
            closed.set(true)
            state.updateAndGet { it.copy(status = ProjectionLaunchStatus.CLOSED, foregroundPackage = null) }
            executor.shutdownNow().forEach { (it as? Future<*>)?.cancel(false) }
        }
        release.close { adapter.close() }
    }
}
