package io.lynativekit.notify

/**
 * On/off bookkeeping for [InboxService]. No Android types, so it can be reasoned about (and tested) on its own.
 *
 * Two things make a plain boolean not enough:
 * - Android 12+ only lets a foreground service start while the app is visible, so a request made in the background
 *   has to wait for the next time the Activity is shown.
 * - Starting a service is asynchronous: an "off" that arrives before the service came up must stop it right after.
 */
internal class InboxState {
    enum class Begin { NOTHING, NOW, WHEN_SHOWN }
    enum class End { NOTHING, AFTER_BEGIN, NOW }

    private enum class Phase { IDLE, BEGINNING, RUNNING, END_AFTER_BEGIN }

    private var wanted = false
    private var waitingForShown = false
    private var phase = Phase.IDLE

    @Synchronized
    fun isWanted(): Boolean = wanted

    @Synchronized
    fun isRunning(): Boolean = phase == Phase.BEGINNING || phase == Phase.RUNNING

    @Synchronized
    fun isWaitingForShown(): Boolean = wanted && waitingForShown && !isRunning()

    /** JS turned the B face switch on. */
    @Synchronized
    fun want(shown: Boolean): Begin {
        wanted = true
        return when (phase) {
            Phase.RUNNING, Phase.BEGINNING -> {
                waitingForShown = false
                Begin.NOTHING
            }
            Phase.END_AFTER_BEGIN -> {
                waitingForShown = false
                phase = Phase.BEGINNING
                Begin.NOTHING
            }
            Phase.IDLE -> if (shown) {
                waitingForShown = false
                phase = Phase.BEGINNING
                Begin.NOW
            } else {
                waitingForShown = true
                Begin.WHEN_SHOWN
            }
        }
    }

    /** The Activity became visible: a start that had to wait can go now. */
    @Synchronized
    fun shown(): Begin {
        if (!wanted || !waitingForShown || phase != Phase.IDLE) return Begin.NOTHING
        waitingForShown = false
        phase = Phase.BEGINNING
        return Begin.NOW
    }

    /** JS turned the switch off, or the Activity holding the business JS is gone. */
    @Synchronized
    fun unwant(): End {
        wanted = false
        waitingForShown = false
        return when (phase) {
            Phase.BEGINNING -> {
                phase = Phase.END_AFTER_BEGIN
                End.AFTER_BEGIN
            }
            Phase.END_AFTER_BEGIN -> End.AFTER_BEGIN
            Phase.RUNNING -> {
                phase = Phase.IDLE
                End.NOW
            }
            Phase.IDLE -> End.NOTHING
        }
    }

    /**
     * The service received its start command. Returns true when it must stop itself at once: switched off meanwhile,
     * or no Activity holds the business JS any more (then a later "shown" starts it again if still wanted).
     */
    @Synchronized
    fun commanded(hostAlive: Boolean): Boolean {
        if (!hostAlive || !wanted || phase == Phase.END_AFTER_BEGIN) {
            phase = Phase.IDLE
            if (wanted && !hostAlive) waitingForShown = true
            return true
        }
        phase = Phase.RUNNING
        return false
    }

    /** startService or startForeground was refused. Try again the next time the Activity is shown. */
    @Synchronized
    fun beginFailed() {
        if (phase == Phase.BEGINNING || phase == Phase.END_AFTER_BEGIN) phase = Phase.IDLE
        if (wanted) waitingForShown = true
    }

    /** The system or the service itself tore the service down. */
    @Synchronized
    fun destroyed() {
        phase = Phase.IDLE
        if (wanted) waitingForShown = true
    }
}
