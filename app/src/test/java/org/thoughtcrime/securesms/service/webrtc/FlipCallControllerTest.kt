/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.service.webrtc

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorManager
import android.media.AudioDeviceInfo
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.logging.Log
import org.signal.ringrtc.CallId
import org.thoughtcrime.securesms.components.webrtc.v2.CallIntent
import org.thoughtcrime.securesms.events.WebRtcViewModel
import org.thoughtcrime.securesms.ringrtc.RemotePeer
import org.thoughtcrime.securesms.service.webrtc.state.WebRtcServiceState
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import org.thoughtcrime.securesms.webrtc.audio.SignalAudioManager.AudioDevice
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
class FlipCallControllerTest {

  companion object {
    @JvmStatic
    @BeforeClass
    fun setUpClass() {
      Log.initialize(SystemOutLogger())
    }
  }

  @get:Rule
  val appDependencies = MockAppDependenciesRule()

  private lateinit var application: Application
  private lateinit var sensorManager: SensorManager
  private lateinit var hingeSensor: Sensor
  private lateinit var scheduler: FakeHingeScheduler
  private lateinit var wakeLock: FakeDebounceWakeLock
  private lateinit var callActions: FakeCallActions
  private lateinit var flipEnabledFlow: MutableStateFlow<Boolean>
  private lateinit var processor: WebRtcActionProcessor

  private val directExecutor = Executor { runnable -> runnable.run() }

  @Before
  fun setUp() {
    application = ApplicationProvider.getApplicationContext()
    sensorManager = mockk(relaxed = true)
    hingeSensor = mockk(relaxed = true)
    every { hingeSensor.type } returns Sensor.TYPE_HINGE_ANGLE
    every { sensorManager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) } returns hingeSensor
    every { sensorManager.registerListener(any(), hingeSensor, SensorManager.SENSOR_DELAY_UI) } returns true

    scheduler = FakeHingeScheduler()
    wakeLock = FakeDebounceWakeLock()
    callActions = FakeCallActions()
    flipEnabledFlow = MutableStateFlow(true)
    processor = mockk(relaxed = true)
  }

  @Test
  fun `Given closed Z Flip 7 and incoming ringing call, when unfolded to 180 degrees or 90 degree Flex Mode, then answers audio-only and opens call screen when unlocked`() {
    for (openAngle in listOf(180.0f, 90.0f)) {
      callActions = FakeCallActions(hasRecordAudio = true, keyguardLocked = false)
      val controller = createController()

      controller.onStateChanged(incomingRinging1to1State(isRemoteVideoOffer = true))
      verify { sensorManager.registerListener(controller.sensorEventListener, hingeSensor, SensorManager.SENSOR_DELAY_UI) }

      controller.onRawHingeAngle(0.0f)
      controller.onRawHingeAngle(openAngle)
      assertThat(wakeLock.isHeld).isTrue()

      scheduler.advanceTimeBy(100L)

      assertThat(wakeLock.isHeld).isFalse()
      assertThat(callActions.acceptedWithVideoArgs).containsExactly(false)
      assertThat(callActions.openCallScreenCount).isEqualTo(1)
      assertThat(callActions.micPermissionPromptCount).isEqualTo(0)

      controller.onStateChanged(idleState())
    }
  }

  @Test
  fun `Given closed Z Flip 7 and locked keyguard, when unfolded to answer incoming call, then accepts audio-only without launching activity over lockscreen`() {
    callActions = FakeCallActions(hasRecordAudio = true, keyguardLocked = true)
    val controller = createController()

    controller.onStateChanged(incomingRinging1to1State())
    controller.onRawHingeAngle(0.0f)
    controller.onRawHingeAngle(180.0f)
    scheduler.advanceTimeBy(100L)

    assertThat(callActions.acceptedWithVideoArgs).containsExactly(false)
    assertThat(callActions.openCallScreenCount).isEqualTo(0)
  }

  @Test
  fun `Given already open phone at 180 or 90 degrees, when incoming call starts ringing, then it never auto-answers`() {
    for (initialAngle in listOf(180.0f, 90.0f, 45.0f)) {
      val controller = createController()
      controller.onStateChanged(incomingRinging1to1State())

      controller.onRawHingeAngle(initialAngle)
      scheduler.advanceTimeBy(500L)
      controller.onRawHingeAngle(180.0f)
      scheduler.advanceTimeBy(500L)

      assertThat(callActions.acceptedWithVideoArgs).isEmpty()
      controller.onStateChanged(idleState())
    }
  }

  @Test
  fun `Given closed phone and incoming ringing call, when pocket peek or sub-100ms bounce occurs, then wake lock releases cleanly and call is not answered`() {
    val controller = createController()
    controller.onStateChanged(incomingRinging1to1State())

    controller.onRawHingeAngle(0.0f)
    assertThat(wakeLock.isHeld).isFalse()

    // Pocket peek < 30 degrees.
    controller.onRawHingeAngle(25.0f)
    assertThat(wakeLock.isHeld).isFalse()

    // Bounce >= 70 degrees for 60ms then retreat below 70 degrees.
    controller.onRawHingeAngle(80.0f)
    assertThat(wakeLock.isHeld).isTrue()
    assertThat(wakeLock.lastTimeoutMs).isEqualTo(FlipCallController.DEBOUNCE_WAKE_LOCK_TIMEOUT_MS)

    scheduler.advanceTimeBy(60L)
    controller.onRawHingeAngle(50.0f)
    assertThat(wakeLock.isHeld).isFalse()

    scheduler.advanceTimeBy(300L)
    assertThat(callActions.acceptedWithVideoArgs).isEmpty()
  }

  @Test
  fun `Given connected call at 180 degrees, when folded into 90 degree Flex Mode, then call stays active until closed to 15 degrees or below`() {
    val controller = createController()
    controller.onStateChanged(connected1to1State(activeDevice = AudioDevice.SPEAKER_PHONE))

    controller.onRawHingeAngle(180.0f)
    controller.onRawHingeAngle(90.0f)
    scheduler.advanceTimeBy(500L)
    assertThat(callActions.localHangupCount).isEqualTo(0)

    // Closing from 90 degree Flex Mode to 0 degrees hangs up.
    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.localHangupCount).isEqualTo(1)
  }

  @Test
  fun `Given open call on earpiece, speaker, or wired headset with a passive paired Watch available, when closed, then call hangs up`() {
    val passiveBluetoothAvailable = setOf(AudioDevice.EARPIECE, AudioDevice.SPEAKER_PHONE, AudioDevice.WIRED_HEADSET, AudioDevice.BLUETOOTH)

    for (activeRoute in listOf(AudioDevice.EARPIECE, AudioDevice.SPEAKER_PHONE, AudioDevice.WIRED_HEADSET)) {
      callActions = FakeCallActions()
      val controller = createController()
      controller.onStateChanged(
        connected1to1State(
          activeDevice = activeRoute,
          availableDevices = passiveBluetoothAvailable
        )
      )

      controller.onRawHingeAngle(180.0f)
      controller.onRawHingeAngle(0.0f)
      scheduler.advanceTimeBy(100L)

      assertThat(callActions.localHangupCount).isEqualTo(1)
    }
  }

  @Test
  fun `Given outgoing dialing, remote ringing, or reconnecting call not on Bluetooth, when closed, then call hangs up`() {
    val states = listOf(
      WebRtcViewModel.State.CALL_OUTGOING,
      WebRtcViewModel.State.CALL_RINGING,
      WebRtcViewModel.State.CALL_RECONNECTING
    )

    for (callState in states) {
      callActions = FakeCallActions()
      val controller = createController()
      val peer = RemotePeer(RecipientId.from(1L), CallId(101L)).apply { dialing() }
      val serviceState = WebRtcServiceState(processor)
        .builder()
        .changeCallInfoState()
        .callState(callState)
        .activePeer(peer)
        .commit()
        .changeLocalDeviceState()
        .setActiveDevice(AudioDevice.EARPIECE)
        .build()

      controller.onStateChanged(serviceState)
      controller.onRawHingeAngle(180.0f)
      controller.onRawHingeAngle(5.0f)
      scheduler.advanceTimeBy(100L)

      assertThat(callActions.localHangupCount).isEqualTo(1)
    }
  }

  @Test
  fun `Given active Bluetooth call, when phone closes and Bluetooth later disconnects while still closed in pocket, then no false hangup occurs`() {
    val controller = createController()
    controller.onStateChanged(connected1to1State(activeDevice = AudioDevice.BLUETOOTH))

    // Start open, then close while on Galaxy Buds Bluetooth audio -> hangup suppressed.
    controller.onRawHingeAngle(180.0f)
    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.localHangupCount).isEqualTo(0)

    // Earbuds disconnect while phone stays closed; audio falls back to EARPIECE and hinge sensor jitters 0..2 degrees.
    controller.onStateChanged(connected1to1State(activeDevice = AudioDevice.EARPIECE))
    controller.onRawHingeAngle(2.0f)
    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(500L)
    assertThat(callActions.localHangupCount).isEqualTo(0)

    // User opens phone to talk on earpiece, then closes phone to end call -> now hangs up.
    controller.onRawHingeAngle(180.0f)
    scheduler.advanceTimeBy(100L)
    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.localHangupCount).isEqualTo(1)
  }

  @Test
  fun `Given active Bluetooth route during incoming ringing call, when closed phone unfolds, then incoming call is still answered`() {
    val controller = createController()
    controller.onStateChanged(incomingRinging1to1State(activeDevice = AudioDevice.BLUETOOTH))

    controller.onRawHingeAngle(0.0f)
    controller.onRawHingeAngle(180.0f)
    scheduler.advanceTimeBy(100L)

    assertThat(callActions.acceptedWithVideoArgs).containsExactly(false)
  }

  @Test
  fun `Given AudioDevice NONE startup race or BLE Audio device types, when phone closes, then Telecom and BLE Audio fallbacks accurately detect Bluetooth`() {
    // 1. Telecom fallback reporting BLUETOOTH suppresses hangup.
    callActions = FakeCallActions(telecomDevice = AudioDevice.BLUETOOTH)
    var controller = createController(sdkInt = 34)
    controller.onStateChanged(connected1to1State(activeDevice = AudioDevice.NONE, usesTelecom = true))
    controller.onRawHingeAngle(180.0f)
    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.localHangupCount).isEqualTo(0)

    // 2. Non-Telecom API 34 BLE Audio (SCO, BLE_HEADSET, BLE_SPEAKER, HEARING_AID, BLE_BROADCAST) suppresses hangup.
    val bleAndBtTypes = listOf(
      AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
      AudioDeviceInfo.TYPE_BLE_HEADSET,
      AudioDeviceInfo.TYPE_BLE_SPEAKER,
      AudioDeviceInfo.TYPE_HEARING_AID,
      AudioDeviceInfo.TYPE_BLE_BROADCAST
    )
    for (platformType in bleAndBtTypes) {
      callActions = FakeCallActions(platformCommDeviceType = platformType)
      controller = createController(sdkInt = 34)
      controller.onStateChanged(connected1to1State(activeDevice = AudioDevice.NONE, usesTelecom = false))
      controller.onRawHingeAngle(180.0f)
      controller.onRawHingeAngle(0.0f)
      scheduler.advanceTimeBy(100L)
      assertThat(callActions.localHangupCount).isEqualTo(0)
    }

    // 3. Non-Telecom API 34 with builtin earpiece communicationDevice hangs up.
    callActions = FakeCallActions(platformCommDeviceType = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
    controller = createController(sdkInt = 34)
    controller.onStateChanged(connected1to1State(activeDevice = AudioDevice.NONE, usesTelecom = false))
    controller.onRawHingeAngle(180.0f)
    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.localHangupCount).isEqualTo(1)

    // 4. API 30 (< 31) legacy SCO fallback.
    callActions = FakeCallActions(legacyScoOn = true)
    controller = createController(sdkInt = 30)
    controller.onStateChanged(connected1to1State(activeDevice = AudioDevice.NONE, usesTelecom = false))
    controller.onRawHingeAngle(180.0f)
    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.localHangupCount).isEqualTo(0)

    assertThat(FlipCallController.isBluetoothCommunicationDeviceType(AudioDeviceInfo.TYPE_BLE_BROADCAST, sdkInt = 32)).isFalse()
    assertThat(FlipCallController.isBluetoothCommunicationDeviceType(AudioDeviceInfo.TYPE_BLE_BROADCAST, sdkInt = 33)).isTrue()
  }

  @Test
  fun `Given call started on FlexWindow cover screen while already closed, when unfolded mid-call and later closed, then stays alive until final close`() {
    val controller = createController()
    controller.onStateChanged(connected1to1State(activeDevice = AudioDevice.SPEAKER_PHONE))

    // Call began with phone shut at 0 degrees -> no hangup.
    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(500L)
    assertThat(callActions.localHangupCount).isEqualTo(0)

    // User unfolds mid-call -> silent posture transition to OPEN (no acceptCall, no hangup).
    controller.onRawHingeAngle(180.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.acceptedWithVideoArgs).isEmpty()
    assertThat(callActions.localHangupCount).isEqualTo(0)

    // User closes phone at end of call -> hangs up.
    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.localHangupCount).isEqualTo(1)
  }

  @Test
  fun `Given 1-to-1 incoming call already accepted or in pre-ringing ANSWERING or denyPending state, then double-answer is prevented and closing after accept hangs up`() {
    val controller = createController()

    // Pre-ringing ANSWERING state does not answer on open.
    val answeringPeer = RemotePeer(RecipientId.from(2L), CallId(202L)).apply { answering() }
    val answeringState = WebRtcServiceState(processor)
      .builder()
      .changeCallInfoState()
      .callState(WebRtcViewModel.State.CALL_INCOMING)
      .activePeer(answeringPeer)
      .build()

    controller.onStateChanged(answeringState)
    controller.onRawHingeAngle(0.0f)
    controller.onRawHingeAngle(180.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.acceptedWithVideoArgs).isEmpty()

    // Already accepted incoming call (peer still LOCAL_RINGING while audio/ICE finishes) never double-answers, and hangs up if immediately closed!
    controller.onStateChanged(idleState())
    controller.onStateChanged(incomingRinging1to1State(isAccepted = true, activeDevice = AudioDevice.EARPIECE))
    controller.onRawHingeAngle(0.0f)
    controller.onRawHingeAngle(180.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.acceptedWithVideoArgs).isEmpty()

    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.localHangupCount).isEqualTo(1)

    // denyPending incoming call never answers on open.
    controller.onStateChanged(idleState())
    controller.onStateChanged(incomingRinging1to1State(isDenyPending = true))
    controller.onRawHingeAngle(0.0f)
    controller.onRawHingeAngle(180.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.acceptedWithVideoArgs).isEmpty()
  }

  @Test
  fun `Given incoming Group Call ring and connected Group Call, when unfolded then answers and when closed then hangs up`() {
    val controller = createController()

    val groupPeer = RemotePeer(RecipientId.from(10L), RemotePeer.GROUP_CALL_ID)
    val incomingGroupRingState = WebRtcServiceState(processor)
      .builder()
      .changeCallInfoState()
      .callState(WebRtcViewModel.State.CALL_INCOMING)
      .groupCallState(WebRtcViewModel.GroupCallState.RINGING)
      .activePeer(groupPeer)
      .build()

    controller.onStateChanged(incomingGroupRingState)
    controller.onRawHingeAngle(0.0f)
    controller.onRawHingeAngle(180.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.acceptedWithVideoArgs).containsExactly(false)

    val connectedGroupState = incomingGroupRingState
      .builder()
      .changeCallInfoState()
      .callState(WebRtcViewModel.State.CALL_CONNECTED)
      .groupCallState(WebRtcViewModel.GroupCallState.CONNECTED_AND_JOINED)
      .commit()
      .changeLocalDeviceState()
      .setActiveDevice(AudioDevice.SPEAKER_PHONE)
      .build()

    controller.onStateChanged(connectedGroupState)
    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.localHangupCount).isEqualTo(1)
  }

  @Test
  fun `Given RECORD_AUDIO permission is missing, when closed phone unfolds during incoming call, then prompts for microphone permission instead of accepting`() {
    callActions = FakeCallActions(hasRecordAudio = false)
    val controller = createController()

    controller.onStateChanged(incomingRinging1to1State())
    controller.onRawHingeAngle(0.0f)
    controller.onRawHingeAngle(180.0f)
    scheduler.advanceTimeBy(100L)

    assertThat(callActions.acceptedWithVideoArgs).isEmpty()
    assertThat(callActions.openCallScreenCount).isEqualTo(0)
    assertThat(callActions.micPermissionPromptCount).isEqualTo(1)
  }

  @Test
  fun `Given ongoing call, when user toggles flip setting OFF and back ON mid-call and later ends call, then listener unregisters and re-registers immediately`() {
    val controller = createController()
    controller.onStateChanged(connected1to1State(activeDevice = AudioDevice.EARPIECE))

    verify(exactly = 1) { sensorManager.registerListener(controller.sensorEventListener, hingeSensor, SensorManager.SENSOR_DELAY_UI) }
    controller.onRawHingeAngle(180.0f)

    // Toggle OFF mid-call while a close debounce is in-flight -> cancels timer, releases wake lock, unregisters sensor.
    controller.onRawHingeAngle(0.0f)
    assertThat(wakeLock.isHeld).isTrue()
    flipEnabledFlow.value = false

    verify(exactly = 1) { sensorManager.unregisterListener(controller.sensorEventListener) }
    assertThat(wakeLock.isHeld).isFalse()
    scheduler.advanceTimeBy(200L)
    assertThat(callActions.localHangupCount).isEqualTo(0)

    // Sensor events while disabled are ignored.
    controller.onRawHingeAngle(180.0f)
    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(200L)
    assertThat(callActions.localHangupCount).isEqualTo(0)

    // Toggle back ON mid-call -> immediately re-registers, establishes fresh baseline, and hangs up on close.
    flipEnabledFlow.value = true
    verify(exactly = 2) { sensorManager.registerListener(controller.sensorEventListener, hingeSensor, SensorManager.SENSOR_DELAY_UI) }

    controller.onRawHingeAngle(180.0f)
    controller.onRawHingeAngle(0.0f)
    scheduler.advanceTimeBy(100L)
    assertThat(callActions.localHangupCount).isEqualTo(1)

    // End call -> unregisters and stops collecting flow.
    controller.onStateChanged(idleState())
    verify(exactly = 2) { sensorManager.unregisterListener(controller.sensorEventListener) }

    flipEnabledFlow.value = false
    flipEnabledFlow.value = true
    verify(exactly = 2) { sensorManager.registerListener(controller.sensorEventListener, hingeSensor, SensorManager.SENSOR_DELAY_UI) }
  }

  @Test
  fun `Given non-foldable device without hinge sensor or pre-API 30 device, when call states change, then controller is a fast no-op`() {
    every { sensorManager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) } returns null
    val nonFoldableController = createController(sdkInt = 34)
    assertThat(nonFoldableController.isSupported).isFalse()

    nonFoldableController.onStateChanged(incomingRinging1to1State())
    nonFoldableController.onRawHingeAngle(0.0f)
    nonFoldableController.onRawHingeAngle(180.0f)
    scheduler.advanceTimeBy(200L)

    verify(exactly = 0) { sensorManager.registerListener(any(), any<Sensor>(), any()) }
    assertThat(callActions.acceptedWithVideoArgs).isEmpty()

    val api29SensorManager: SensorManager = mockk(relaxed = true)
    val api29Controller = FlipCallController(
      context = application,
      serviceExecutor = directExecutor,
      sensorManager = api29SensorManager,
      sdkInt = 29,
      scheduler = scheduler,
      wakeLock = wakeLock,
      isFlipEnabled = { true },
      flipEnabledFlowProvider = { flipEnabledFlow },
      callActions = callActions
    )
    assertThat(api29Controller.isSupported).isFalse()
    api29Controller.onStateChanged(incomingRinging1to1State())
    verify(exactly = 0) { api29SensorManager.getDefaultSensor(any()) }
  }

  @Test
  fun `Given DefaultCallActions and real SensorEvent dispatch, when unfolded with or without RECORD_AUDIO permission, then SignalCallManager and CallIntent behave as expected`() {
    val signalCallManager: SignalCallManager = mockk(relaxed = true)
    val defaultActions = FlipCallController.DefaultCallActions(application, signalCallManager)
    val controller = FlipCallController(
      context = application,
      serviceExecutor = directExecutor,
      sensorManager = sensorManager,
      sdkInt = 34,
      scheduler = scheduler,
      wakeLock = wakeLock,
      isFlipEnabled = { flipEnabledFlow.value },
      flipEnabledFlowProvider = { flipEnabledFlow },
      callActions = defaultActions
    )

    val keyguardManager = application.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

    // 1. Granted RECORD_AUDIO + unlocked keyguard -> acceptCall(false) + SHOW_ANSWERING activity intent.
    shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
    shadowOf(keyguardManager).setKeyguardLocked(false)
    controller.onStateChanged(incomingRinging1to1State())

    controller.sensorEventListener.onSensorChanged(createSensorEvent(hingeSensor, 0.0f))
    controller.sensorEventListener.onSensorChanged(createSensorEvent(hingeSensor, 180.0f))
    scheduler.advanceTimeBy(100L)

    verify(exactly = 1) { signalCallManager.acceptCall(false) }
    val unlockedIntent = shadowOf(application).nextStartedActivity
    assertThat(unlockedIntent).isNotNull()
    assertThat(CallIntent(unlockedIntent!!).action).isEqualTo(CallIntent.Action.SHOW_ANSWERING)

    // 2. Granted RECORD_AUDIO + locked keyguard -> acceptCall(false), no activity start.
    controller.onStateChanged(idleState())
    shadowOf(keyguardManager).setKeyguardLocked(true)
    controller.onStateChanged(incomingRinging1to1State())

    controller.sensorEventListener.onSensorChanged(createSensorEvent(hingeSensor, 0.0f))
    controller.sensorEventListener.onSensorChanged(createSensorEvent(hingeSensor, 180.0f))
    scheduler.advanceTimeBy(100L)

    verify(exactly = 2) { signalCallManager.acceptCall(false) }
    assertThat(shadowOf(application).nextStartedActivity).isNull()

    // 3. Denied RECORD_AUDIO -> prompts to open call screen with ANSWER_AUDIO instead of calling acceptCall.
    controller.onStateChanged(idleState())
    shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
    controller.onStateChanged(incomingRinging1to1State())

    controller.sensorEventListener.onSensorChanged(createSensorEvent(hingeSensor, 0.0f))
    controller.sensorEventListener.onSensorChanged(createSensorEvent(hingeSensor, 180.0f))
    scheduler.advanceTimeBy(100L)

    verify(exactly = 2) { signalCallManager.acceptCall(false) }
    val permissionPromptIntent = shadowOf(application).nextStartedActivity
    assertThat(permissionPromptIntent).isNotNull()
    assertThat(CallIntent(permissionPromptIntent!!).action).isEqualTo(CallIntent.Action.ANSWER_AUDIO)
  }

  private fun createController(sdkInt: Int = 34): FlipCallController {
    return FlipCallController(
      context = application,
      serviceExecutor = directExecutor,
      sensorManager = sensorManager,
      sdkInt = sdkInt,
      scheduler = scheduler,
      wakeLock = wakeLock,
      isFlipEnabled = { flipEnabledFlow.value },
      flipEnabledFlowProvider = { flipEnabledFlow },
      callActions = callActions
    )
  }

  private fun idleState(): WebRtcServiceState {
    return WebRtcServiceState(processor)
  }

  private fun incomingRinging1to1State(
    isRemoteVideoOffer: Boolean = false,
    isAccepted: Boolean = false,
    isDenyPending: Boolean = false,
    activeDevice: AudioDevice = AudioDevice.NONE
  ): WebRtcServiceState {
    val peer = RemotePeer(RecipientId.from(1L), CallId(100L)).apply {
      answering()
      localRinging()
    }
    return WebRtcServiceState(processor)
      .builder()
      .changeCallInfoState()
      .callState(WebRtcViewModel.State.CALL_INCOMING)
      .activePeer(peer)
      .putRemotePeer(peer)
      .commit()
      .changeCallSetupState(peer.callId)
      .isRemoteVideoOffer(isRemoteVideoOffer)
      .accepted(isAccepted)
      .denyPending(isDenyPending)
      .commit()
      .changeLocalDeviceState()
      .setActiveDevice(activeDevice)
      .build()
  }

  private fun connected1to1State(
    activeDevice: AudioDevice = AudioDevice.EARPIECE,
    availableDevices: Set<AudioDevice> = setOf(activeDevice),
    usesTelecom: Boolean = false
  ): WebRtcServiceState {
    val peer = RemotePeer(RecipientId.from(1L), CallId(100L)).apply {
      dialing()
      remoteRinging()
      connected()
    }
    return WebRtcServiceState(processor)
      .builder()
      .changeCallInfoState()
      .callState(WebRtcViewModel.State.CALL_CONNECTED)
      .activePeer(peer)
      .putRemotePeer(peer)
      .commit()
      .changeCallSetupState(peer.callId)
      .usesTelecom(usesTelecom)
      .commit()
      .changeLocalDeviceState()
      .setActiveDevice(activeDevice)
      .setAvailableDevices(availableDevices)
      .build()
  }

  private fun createSensorEvent(sensor: Sensor, angleDegrees: Float): SensorEvent {
    val constructor = SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
    constructor.isAccessible = true
    return constructor.newInstance(1).apply {
      this.sensor = sensor
      this.values[0] = angleDegrees
    }
  }

  private class FakeDebounceWakeLock : FlipCallController.DebounceWakeLock {
    var isHeld: Boolean = false
    var lastTimeoutMs: Long = 0L

    override fun acquire(timeoutMs: Long) {
      isHeld = true
      lastTimeoutMs = timeoutMs
    }

    override fun release() {
      isHeld = false
    }
  }

  private class FakeCallActions(
    private val hasRecordAudio: Boolean = true,
    private val keyguardLocked: Boolean = false,
    private val telecomDevice: AudioDevice = AudioDevice.NONE,
    private val platformCommDeviceType: Int? = null,
    private val legacyScoOn: Boolean = false
  ) : FlipCallController.CallActions {

    val acceptedWithVideoArgs = mutableListOf<Boolean>()
    var openCallScreenCount: Int = 0
    var micPermissionPromptCount: Int = 0
    var localHangupCount: Int = 0

    override fun hasRecordAudioPermission(): Boolean = hasRecordAudio

    override fun isKeyguardLocked(): Boolean = keyguardLocked

    override fun acceptCall(answerWithVideo: Boolean) {
      acceptedWithVideoArgs += answerWithVideo
    }

    override fun openCallScreenForAnswering() {
      openCallScreenCount++
    }

    override fun promptForMicrophonePermissionToAnswer() {
      micPermissionPromptCount++
    }

    override fun localHangup() {
      localHangupCount++
    }

    override fun getTelecomActiveAudioDevice(recipientId: RecipientId): AudioDevice = telecomDevice

    override fun getPlatformCommunicationDeviceType(): Int? = platformCommDeviceType

    override fun isLegacyBluetoothScoOn(): Boolean = legacyScoOn
  }
}
