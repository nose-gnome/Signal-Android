/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.service.webrtc

/**
 * Pure hinge-angle posture state machine for clamshell foldables (e.g., Galaxy Z Flip 7).
 *
 * Uses a wide hysteresis deadband ([CLOSED_MAX_DEGREES]..[OPEN_MIN_DEGREES]) and a
 * [SETTLE_DEBOUNCE_MS] settle window so that:
 * - Baseline posture registration never auto-answers or auto-hangs-up.
 * - Opening into either 90-degree Flex Mode or 180-degree flat answers incoming ringing calls,
 *   while ignoring brief pocket peeks (< 30 degrees) and avoiding cover-screen audio posture traps.
 * - Folding from 180 degrees into 90-degree Flex Mode stays [Posture.OPEN] without hanging up.
 * - Closing to <= [CLOSED_MAX_DEGREES] always commits [Posture.CLOSED] before emitting
 *   [Transition.CLOSED], even if the caller suppresses hangup (e.g., active Bluetooth audio).
 */
class FlipHingeStateMachine(
  private val scheduler: Scheduler,
  private val settleDebounceMs: Long = SETTLE_DEBOUNCE_MS,
  private val onTransition: (Transition) -> Unit
) {

  companion object {
    const val CLOSED_MAX_DEGREES = 15.0f
    const val OPEN_MIN_DEGREES = 70.0f
    const val INITIAL_OPEN_MIN_DEGREES = 35.0f
    const val SETTLE_DEBOUNCE_MS = 100L
  }

  enum class Posture {
    UNKNOWN,
    CLOSED,
    OPEN
  }

  enum class Transition {
    OPENED,
    CLOSED
  }

  fun interface Cancellable {
    fun cancel()
  }

  fun interface Scheduler {
    fun schedule(delayMs: Long, action: () -> Unit): Cancellable
  }

  var posture: Posture = Posture.UNKNOWN
    private set

  private var seenAmbiguousInitialSample: Boolean = false
  private var pendingTransition: Transition? = null
  private var pendingTimer: Cancellable? = null

  val isTransitionPending: Boolean
    get() = pendingTimer != null

  fun onHingeAngle(angleDegrees: Float) {
    if (!angleDegrees.isFinite()) {
      return
    }

    when (posture) {
      Posture.UNKNOWN -> {
        if (angleDegrees <= CLOSED_MAX_DEGREES) {
          seenAmbiguousInitialSample = false
          posture = Posture.CLOSED
        } else if (!seenAmbiguousInitialSample && angleDegrees >= INITIAL_OPEN_MIN_DEGREES) {
          posture = Posture.OPEN
        } else if (angleDegrees >= OPEN_MIN_DEGREES) {
          seenAmbiguousInitialSample = false
          posture = Posture.OPEN
        } else {
          seenAmbiguousInitialSample = true
        }
      }

      Posture.CLOSED -> {
        if (angleDegrees >= OPEN_MIN_DEGREES) {
          scheduleTransitionIfNeeded(Transition.OPENED, Posture.OPEN)
        } else {
          cancelPendingTimer()
        }
      }

      Posture.OPEN -> {
        if (angleDegrees <= CLOSED_MAX_DEGREES) {
          scheduleTransitionIfNeeded(Transition.CLOSED, Posture.CLOSED)
        } else {
          cancelPendingTimer()
        }
      }
    }
  }

  fun reset() {
    cancelPendingTimer()
    seenAmbiguousInitialSample = false
    posture = Posture.UNKNOWN
  }

  private fun scheduleTransitionIfNeeded(transition: Transition, targetPosture: Posture) {
    if (pendingTransition == transition && pendingTimer != null) {
      return
    }

    cancelPendingTimer()
    pendingTransition = transition
    val expectedSourcePosture = posture

    val timer = scheduler.schedule(settleDebounceMs) {
      if (pendingTransition == transition && posture == expectedSourcePosture) {
        pendingTimer = null
        pendingTransition = null
        posture = targetPosture
        onTransition(transition)
      }
    }

    if (pendingTransition == transition) {
      pendingTimer = timer
    }
  }

  private fun cancelPendingTimer() {
    val timer = pendingTimer
    pendingTimer = null
    pendingTransition = null
    timer?.cancel()
  }
}
