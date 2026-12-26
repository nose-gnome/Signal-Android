/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.service.webrtc

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import org.junit.Before
import org.junit.Test
import org.thoughtcrime.securesms.service.webrtc.FlipHingeStateMachine.Posture
import org.thoughtcrime.securesms.service.webrtc.FlipHingeStateMachine.Transition

class FlipHingeStateMachineTest {

  private lateinit var scheduler: FakeHingeScheduler
  private lateinit var transitions: MutableList<Transition>
  private lateinit var stateMachine: FlipHingeStateMachine

  @Before
  fun setUp() {
    scheduler = FakeHingeScheduler()
    transitions = mutableListOf()
    stateMachine = FlipHingeStateMachine(
      scheduler = scheduler,
      onTransition = { transitions += it }
    )
  }

  @Test
  fun `Given initial angle at or below 15 degrees, when baseline sample arrives, then posture resolves to CLOSED with no transition`() {
    stateMachine.onHingeAngle(0.0f)
    scheduler.advanceTimeBy(500L)

    assertThat(stateMachine.posture).isEqualTo(Posture.CLOSED)
    assertThat(stateMachine.isTransitionPending).isFalse()
    assertThat(transitions).isEmpty()

    stateMachine.reset()
    stateMachine.onHingeAngle(FlipHingeStateMachine.CLOSED_MAX_DEGREES)
    scheduler.advanceTimeBy(500L)

    assertThat(stateMachine.posture).isEqualTo(Posture.CLOSED)
    assertThat(transitions).isEmpty()
  }

  @Test
  fun `Given initial angle at or above 35 degrees, when baseline sample arrives, then posture resolves to OPEN with no transition`() {
    for (initialAngle in listOf(FlipHingeStateMachine.INITIAL_OPEN_MIN_DEGREES, 90.0f, 180.0f)) {
      stateMachine.reset()
      stateMachine.onHingeAngle(initialAngle)
      scheduler.advanceTimeBy(500L)

      assertThat(stateMachine.posture).isEqualTo(Posture.OPEN)
      assertThat(stateMachine.isTransitionPending).isFalse()
      assertThat(transitions).isEmpty()
    }
  }

  @Test
  fun `Given ambiguous initial angle between 15 and 35 degrees, when subsequent samples arrive, then it stays UNKNOWN until reaching 15 or 70 degrees without emitting`() {
    stateMachine.onHingeAngle(25.0f)
    assertThat(stateMachine.posture).isEqualTo(Posture.UNKNOWN)

    // 50 degrees is >= 35 but < 70; after an ambiguous initial sample it must remain UNKNOWN until >= 70.
    stateMachine.onHingeAngle(50.0f)
    assertThat(stateMachine.posture).isEqualTo(Posture.UNKNOWN)

    stateMachine.onHingeAngle(70.0f)
    scheduler.advanceTimeBy(500L)
    assertThat(stateMachine.posture).isEqualTo(Posture.OPEN)
    assertThat(transitions).isEmpty()

    // Also verify ambiguous -> <= 15 degrees resolves to CLOSED with no transition.
    stateMachine.reset()
    stateMachine.onHingeAngle(20.0f)
    assertThat(stateMachine.posture).isEqualTo(Posture.UNKNOWN)

    stateMachine.onHingeAngle(15.0f)
    scheduler.advanceTimeBy(500L)
    assertThat(stateMachine.posture).isEqualTo(Posture.CLOSED)
    assertThat(transitions).isEmpty()
  }

  @Test
  fun `Given CLOSED baseline, when unfolded to 180 degrees and held for 100ms, then posture becomes OPEN and emits OPENED`() {
    stateMachine.onHingeAngle(0.0f)
    assertThat(stateMachine.posture).isEqualTo(Posture.CLOSED)

    stateMachine.onHingeAngle(180.0f)
    assertThat(stateMachine.isTransitionPending).isTrue()

    scheduler.advanceTimeBy(99L)
    assertThat(stateMachine.posture).isEqualTo(Posture.CLOSED)
    assertThat(transitions).isEmpty()

    scheduler.advanceTimeBy(1L)
    assertThat(stateMachine.posture).isEqualTo(Posture.OPEN)
    assertThat(stateMachine.isTransitionPending).isFalse()
    assertThat(transitions).containsExactly(Transition.OPENED)
  }

  @Test
  fun `Given CLOSED baseline, when unfolded into 90 degree Flex Mode or 70 degree threshold for 100ms, then it emits OPENED`() {
    for (targetAngle in listOf(FlipHingeStateMachine.OPEN_MIN_DEGREES, 90.0f)) {
      transitions.clear()
      stateMachine.reset()
      stateMachine.onHingeAngle(5.0f)

      stateMachine.onHingeAngle(targetAngle)
      scheduler.advanceTimeBy(FlipHingeStateMachine.SETTLE_DEBOUNCE_MS)

      assertThat(stateMachine.posture).isEqualTo(Posture.OPEN)
      assertThat(transitions).containsExactly(Transition.OPENED)
    }
  }

  @Test
  fun `Given CLOSED baseline, when unfolding smoothly across multiple samples at or above 70 degrees, then debounce does not restart on intermediate samples`() {
    stateMachine.onHingeAngle(0.0f)

    stateMachine.onHingeAngle(75.0f)
    scheduler.advanceTimeBy(40L)
    stateMachine.onHingeAngle(125.0f)
    scheduler.advanceTimeBy(40L)
    stateMachine.onHingeAngle(180.0f)

    assertThat(transitions).isEmpty()

    scheduler.advanceTimeBy(20L)
    assertThat(stateMachine.posture).isEqualTo(Posture.OPEN)
    assertThat(transitions).containsExactly(Transition.OPENED)
  }

  @Test
  fun `Given CLOSED baseline, when pocket peek stays below 70 degrees or bounces below 70 degrees within 100ms, then no transition is emitted`() {
    stateMachine.onHingeAngle(0.0f)

    // Brief pocket peek (< 30 degrees cover-screen posture threshold) and 69.9 degrees below threshold.
    stateMachine.onHingeAngle(28.0f)
    assertThat(stateMachine.isTransitionPending).isFalse()
    stateMachine.onHingeAngle(69.9f)
    assertThat(stateMachine.isTransitionPending).isFalse()
    scheduler.advanceTimeBy(300L)
    assertThat(transitions).isEmpty()

    // HAL spike >= 70 degrees for only 60ms before retreating to 60 degrees.
    stateMachine.onHingeAngle(85.0f)
    assertThat(stateMachine.isTransitionPending).isTrue()
    scheduler.advanceTimeBy(60L)
    stateMachine.onHingeAngle(60.0f)
    assertThat(stateMachine.isTransitionPending).isFalse()

    scheduler.advanceTimeBy(300L)
    assertThat(stateMachine.posture).isEqualTo(Posture.CLOSED)
    assertThat(transitions).isEmpty()
  }

  @Test
  fun `Given OPEN baseline at 180 degrees, when folded to 90 degree Flex Mode or above 15 degrees, then posture stays OPEN and never emits CLOSED`() {
    stateMachine.onHingeAngle(180.0f)
    assertThat(stateMachine.posture).isEqualTo(Posture.OPEN)

    for (flexAngle in listOf(135.0f, 90.0f, 75.0f, 40.0f, 15.1f)) {
      stateMachine.onHingeAngle(flexAngle)
      scheduler.advanceTimeBy(500L)
      assertThat(stateMachine.posture).isEqualTo(Posture.OPEN)
      assertThat(stateMachine.isTransitionPending).isFalse()
      assertThat(transitions).isEmpty()
    }
  }

  @Test
  fun `Given OPEN posture, when closed to 15 degrees or below for 100ms, then posture commits CLOSED before onTransition fires`() {
    var postureObservedInCallback: Posture? = null
    val callbackCheckingMachine = FlipHingeStateMachine(
      scheduler = scheduler,
      onTransition = { transition ->
        postureObservedInCallback = callbackCheckingMachinePostureGetter()
        transitions += transition
      }
    )
    lateinit var machineRef: FlipHingeStateMachine
    callbackCheckingMachinePostureGetter = { machineRef.posture }
    machineRef = callbackCheckingMachine

    callbackCheckingMachine.onHingeAngle(90.0f)
    assertThat(callbackCheckingMachine.posture).isEqualTo(Posture.OPEN)

    callbackCheckingMachine.onHingeAngle(15.0f)
    scheduler.advanceTimeBy(99L)
    assertThat(callbackCheckingMachine.posture).isEqualTo(Posture.OPEN)
    assertThat(transitions).isEmpty()

    scheduler.advanceTimeBy(1L)
    assertThat(postureObservedInCallback).isEqualTo(Posture.CLOSED)
    assertThat(callbackCheckingMachine.posture).isEqualTo(Posture.CLOSED)
    assertThat(transitions).containsExactly(Transition.CLOSED)
  }

  @Test
  fun `Given OPEN posture, when closing bounces above 15 degrees within 100ms, then pending close timer is cancelled`() {
    stateMachine.onHingeAngle(180.0f)

    stateMachine.onHingeAngle(10.0f)
    assertThat(stateMachine.isTransitionPending).isTrue()

    scheduler.advanceTimeBy(50L)
    stateMachine.onHingeAngle(22.0f)
    assertThat(stateMachine.isTransitionPending).isFalse()

    scheduler.advanceTimeBy(200L)
    assertThat(stateMachine.posture).isEqualTo(Posture.OPEN)
    assertThat(transitions).isEmpty()
  }

  @Test
  fun `Given pending transition, when reset or non-finite samples arrive, then state remains safe and reset clears pending timer`() {
    stateMachine.onHingeAngle(0.0f)
    stateMachine.onHingeAngle(Float.NaN)
    stateMachine.onHingeAngle(Float.POSITIVE_INFINITY)
    stateMachine.onHingeAngle(Float.NEGATIVE_INFINITY)
    assertThat(stateMachine.posture).isEqualTo(Posture.CLOSED)

    stateMachine.onHingeAngle(180.0f)
    assertThat(stateMachine.isTransitionPending).isTrue()

    // NaN during pending timer does not cancel or corrupt it.
    stateMachine.onHingeAngle(Float.NaN)
    assertThat(stateMachine.isTransitionPending).isTrue()

    // reset() cancels pending timer and restores UNKNOWN posture.
    stateMachine.reset()
    assertThat(stateMachine.posture).isEqualTo(Posture.UNKNOWN)
    assertThat(stateMachine.isTransitionPending).isFalse()

    scheduler.advanceTimeBy(500L)
    assertThat(transitions).isEmpty()
  }

  private var callbackCheckingMachinePostureGetter: () -> Posture = { Posture.UNKNOWN }
}

internal class FakeHingeScheduler : FlipHingeStateMachine.Scheduler {

  private data class ScheduledTask(
    val runAtMs: Long,
    val order: Long,
    val action: () -> Unit,
    var cancelled: Boolean = false
  )

  private var nowMs: Long = 0L
  private var nextOrder: Long = 0L
  private val tasks = mutableListOf<ScheduledTask>()

  override fun schedule(delayMs: Long, action: () -> Unit): FlipHingeStateMachine.Cancellable {
    val task = ScheduledTask(
      runAtMs = nowMs + delayMs,
      order = nextOrder++,
      action = action
    )
    tasks += task
    return FlipHingeStateMachine.Cancellable {
      task.cancelled = true
      tasks.remove(task)
    }
  }

  fun advanceTimeBy(deltaMs: Long) {
    require(deltaMs >= 0L)
    val targetMs = nowMs + deltaMs
    while (true) {
      val next = tasks
        .filter { !it.cancelled && it.runAtMs <= targetMs }
        .minWithOrNull(compareBy<ScheduledTask> { it.runAtMs }.thenBy { it.order })
        ?: break

      tasks.remove(next)
      nowMs = next.runAtMs
      if (!next.cancelled) {
        next.action()
      }
    }
    nowMs = targetMs
  }
}
