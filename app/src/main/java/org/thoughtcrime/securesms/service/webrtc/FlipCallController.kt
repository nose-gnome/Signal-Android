/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.service.webrtc

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioDeviceInfo
import android.os.Build
import android.os.PowerManager
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.permissions.Permissions
import org.signal.core.util.ServiceUtil
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.webrtc.v2.CallIntent
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.events.WebRtcViewModel
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.ringrtc.CallState
import org.thoughtcrime.securesms.service.webrtc.state.WebRtcServiceState
import org.thoughtcrime.securesms.webrtc.audio.SignalAudioManager
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates foldable hinge open/close call actions with [SignalCallManager].
 *
 * - Registers [Sensor.TYPE_HINGE_ANGLE] only while a call is ongoing and the user setting is enabled.
 * - Executes all call state updates, setting-flow reactions, sensor samples, and debounce callbacks on
 *   [SignalCallManager]'s serial `serviceExecutor` so there are zero data races on [latestServiceState].
 * - Answers unanswered incoming ringing calls on [FlipHingeStateMachine.Transition.OPENED] with
 *   `answerWithVideo = false` (preserving camera privacy, matching [TelecomCallController]).
 * - Hangs up active/outgoing calls on [FlipHingeStateMachine.Transition.CLOSED] unless call audio is
 *   actively routed to a Bluetooth communication endpoint (SCO, BLE Audio, or Hearing Aid).
 */
class FlipCallController @VisibleForTesting internal constructor(
  context: Context,
  private val serviceExecutor: Executor,
  private val sensorManager: SensorManager?,
  private val sdkInt: Int = Build.VERSION.SDK_INT,
  scheduler: FlipHingeStateMachine.Scheduler? = null,
  private val wakeLock: DebounceWakeLock = AndroidDebounceWakeLock(context),
  private val isFlipEnabled: () -> Boolean = { SignalStore.settings.isFlipToAnswerAndEndCallsEnabled },
  private val flipEnabledFlowProvider: () -> Flow<Boolean> = { SignalStore.settings.isFlipToAnswerAndEndCallsEnabledFlow },
  private val callActions: CallActions
) {

  constructor(
    context: Context,
    signalCallManager: SignalCallManager,
    serviceExecutor: Executor
  ) : this(
    context = context,
    serviceExecutor = serviceExecutor,
    sensorManager = ServiceUtil.getSensorManager(context),
    callActions = DefaultCallActions(context, signalCallManager)
  )

  companion object {
    private val TAG = Log.tag(FlipCallController::class.java)

    private const val MIN_HINGE_SENSOR_SDK = 30
    internal const val DEBOUNCE_WAKE_LOCK_TIMEOUT_MS = 250L
    private const val WAKE_LOCK_TAG = "signal:flip-hinge"

    @SuppressLint("InlinedApi")
    @VisibleForTesting
    internal fun isBluetoothCommunicationDeviceType(deviceType: Int, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
      if (sdkInt < 31) {
        return false
      }
      return deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET ||
        deviceType == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
        deviceType == AudioDeviceInfo.TYPE_HEARING_AID ||
        (sdkInt >= 33 && deviceType == AudioDeviceInfo.TYPE_BLE_BROADCAST)
    }
  }

  internal interface DebounceWakeLock {
    fun acquire(timeoutMs: Long)
    fun release()
  }

  internal interface CallActions {
    fun hasRecordAudioPermission(): Boolean
    fun isKeyguardLocked(): Boolean
    fun acceptCall(answerWithVideo: Boolean)
    fun openCallScreenForAnswering()
    fun promptForMicrophonePermissionToAnswer()
    fun localHangup()
    fun getTelecomActiveAudioDevice(recipientId: RecipientId): SignalAudioManager.AudioDevice
    fun getPlatformCommunicationDeviceType(): Int?
    fun isLegacyBluetoothScoOn(): Boolean
  }

  @SuppressLint("InlinedApi")
  private val hingeSensor: Sensor? = if (sdkInt >= MIN_HINGE_SENSOR_SDK) {
    try {
      sensorManager?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)
    } catch (e: Exception) {
      Log.w(TAG, "Unable to query hinge angle sensor", e)
      null
    }
  } else {
    null
  }

  val isSupported: Boolean
    get() = hingeSensor != null

  private val scope = CoroutineScope(SupervisorJob() + serviceExecutor.asCoroutineDispatcher())
  private val delegateScheduler: FlipHingeStateMachine.Scheduler = scheduler ?: CoroutineExecutorScheduler(scope)

  private var activeTimerToken: Any? = null

  private val stateMachine = FlipHingeStateMachine(
    scheduler = WakeLockScheduler(),
    onTransition = ::handleHingeTransition
  )

  private val listenerActiveFlag = AtomicBoolean(false)
  private var listenerRegistered: Boolean = false
  private var settingCollectionJob: Job? = null
  private var latestServiceState: WebRtcServiceState? = null

  @VisibleForTesting
  internal val sensorEventListener = object : SensorEventListener {
    @SuppressLint("InlinedApi")
    override fun onSensorChanged(event: SensorEvent?) {
      if (event?.sensor?.type != Sensor.TYPE_HINGE_ANGLE) {
        return
      }
      val values = event.values
      if (values == null || values.isEmpty()) {
        return
      }
      onRawHingeAngle(values[0])
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
  }

  /**
   * Invoked on [SignalCallManager]'s serial `serviceExecutor` whenever [WebRtcServiceState] changes.
   */
  @WorkerThread
  fun onStateChanged(serviceState: WebRtcServiceState) {
    if (!isSupported) {
      return
    }

    latestServiceState = serviceState
    val inOngoingCall = serviceState.callInfoState.callState.inOngoingCall

    if (inOngoingCall) {
      ensureSettingCollectionStarted()
      updateSensorRegistration(isFlipEnabled())
    } else {
      stopSettingCollection()
      unregisterSensorAndReset()
    }
  }

  @VisibleForTesting
  internal fun onRawHingeAngle(angleDegrees: Float) {
    if (!listenerActiveFlag.get()) {
      return
    }

    wakeLock.acquire(DEBOUNCE_WAKE_LOCK_TIMEOUT_MS)
    serviceExecutor.execute {
      if (listenerRegistered) {
        stateMachine.onHingeAngle(angleDegrees)
        if (!stateMachine.isTransitionPending && activeTimerToken == null) {
          wakeLock.release()
        }
      } else {
        wakeLock.release()
      }
    }
  }

  private fun ensureSettingCollectionStarted() {
    if (settingCollectionJob != null) {
      return
    }

    settingCollectionJob = scope.launch {
      flipEnabledFlowProvider()
        .distinctUntilChanged()
        .collect { enabled ->
          updateSensorRegistration(enabled)
        }
    }
  }

  private fun stopSettingCollection() {
    settingCollectionJob?.cancel()
    settingCollectionJob = null
  }

  private fun updateSensorRegistration(settingEnabled: Boolean) {
    val inOngoingCall = latestServiceState?.callInfoState?.callState?.inOngoingCall == true
    val shouldRegister = inOngoingCall && settingEnabled

    if (shouldRegister == listenerRegistered) {
      return
    }

    if (shouldRegister) {
      registerSensor()
    } else {
      unregisterSensorAndReset()
    }
  }

  private fun registerSensor() {
    val sensor = hingeSensor ?: return
    val manager = sensorManager ?: return

    stateMachine.reset()
    listenerActiveFlag.set(true)

    val registered = try {
      manager.registerListener(sensorEventListener, sensor, SensorManager.SENSOR_DELAY_UI)
    } catch (e: Exception) {
      Log.w(TAG, "Failed to register hinge angle sensor listener", e)
      false
    }

    if (registered) {
      listenerRegistered = true
      Log.i(TAG, "Registered hinge angle sensor listener for ongoing call")
    } else {
      listenerActiveFlag.set(false)
      listenerRegistered = false
      Log.w(TAG, "SensorManager declined hinge angle sensor registration")
    }
  }

  private fun unregisterSensorAndReset() {
    listenerActiveFlag.set(false)
    if (listenerRegistered) {
      try {
        sensorManager?.unregisterListener(sensorEventListener)
      } catch (e: Exception) {
        Log.w(TAG, "Error unregistering hinge angle sensor listener", e)
      }
      listenerRegistered = false
      Log.i(TAG, "Unregistered hinge angle sensor listener")
    }

    activeTimerToken = null
    stateMachine.reset()
    wakeLock.release()
  }

  private fun handleHingeTransition(transition: FlipHingeStateMachine.Transition) {
    if (!listenerRegistered || !isFlipEnabled()) {
      return
    }

    val state = latestServiceState ?: return

    when (transition) {
      FlipHingeStateMachine.Transition.OPENED -> handleFlipOpened(state)
      FlipHingeStateMachine.Transition.CLOSED -> handleFlipClosed(state)
    }
  }

  private fun handleFlipOpened(state: WebRtcServiceState) {
    if (!isUnansweredIncomingRingingCall(state)) {
      Log.d(TAG, "Flip opened in non-ringing or already-handled state (${state.callInfoState.callState}), ignoring")
      return
    }

    val hasRecordAudio = callActions.hasRecordAudioPermission()
    Log.i(TAG, "Flip opened during incoming ringing call, answering (hasRecordAudio=$hasRecordAudio)")

    if (hasRecordAudio) {
      callActions.acceptCall(false)
      if (callActions.isKeyguardLocked()) {
        Log.i(TAG, "Answered by flip-open while locked, leaving call screen closed")
      } else {
        Log.i(TAG, "Answered by flip-open while unlocked, opening call screen")
        callActions.openCallScreenForAnswering()
      }
    } else {
      Log.w(TAG, "Flip-open answer without RECORD_AUDIO permission, prompting to open call screen")
      callActions.promptForMicrophonePermissionToAnswer()
    }
  }

  private fun handleFlipClosed(state: WebRtcServiceState) {
    if (!isActiveOrOutgoingCall(state)) {
      Log.d(TAG, "Flip closed outside active/outgoing call state (${state.callInfoState.callState}), ignoring")
      return
    }

    if (isCallRoutedToBluetooth(state)) {
      Log.i(TAG, "Flip closed while call audio is actively routed to Bluetooth, keeping call alive")
      return
    }

    Log.i(TAG, "Flip closed during active/outgoing call without Bluetooth audio route, hanging up")
    callActions.localHangup()
  }

  @VisibleForTesting
  internal fun isUnansweredIncomingRingingCall(state: WebRtcServiceState): Boolean {
    val callInfo = state.callInfoState
    if (callInfo.callState != WebRtcViewModel.State.CALL_INCOMING) {
      return false
    }

    if (callInfo.groupState == WebRtcViewModel.GroupCallState.RINGING) {
      return true
    }

    val activePeer = callInfo.activePeer ?: return false
    val setupState = state.getCallSetupState(activePeer)
    return activePeer.state == CallState.LOCAL_RINGING && !setupState.isAccepted && !setupState.denyPending
  }

  @VisibleForTesting
  internal fun isActiveOrOutgoingCall(state: WebRtcServiceState): Boolean {
    val callInfo = state.callInfoState
    return when (callInfo.callState) {
      WebRtcViewModel.State.CALL_OUTGOING,
      WebRtcViewModel.State.CALL_RINGING,
      WebRtcViewModel.State.CALL_CONNECTED,
      WebRtcViewModel.State.CALL_RECONNECTING -> true

      WebRtcViewModel.State.CALL_INCOMING -> {
        val activePeer = callInfo.activePeer
        activePeer != null && state.getCallSetupState(activePeer).isAccepted
      }

      else -> false
    }
  }

  @VisibleForTesting
  internal fun isCallRoutedToBluetooth(state: WebRtcServiceState): Boolean {
    return when (state.localDeviceState.activeDevice) {
      SignalAudioManager.AudioDevice.BLUETOOTH -> true

      SignalAudioManager.AudioDevice.EARPIECE,
      SignalAudioManager.AudioDevice.SPEAKER_PHONE,
      SignalAudioManager.AudioDevice.WIRED_HEADSET -> false

      SignalAudioManager.AudioDevice.NONE -> isFallbackAudioRoutedToBluetooth(state)
    }
  }

  private fun isFallbackAudioRoutedToBluetooth(state: WebRtcServiceState): Boolean {
    val activePeer = state.callInfoState.activePeer
    if (activePeer != null && state.getCallSetupState(activePeer).usesTelecom) {
      when (callActions.getTelecomActiveAudioDevice(activePeer.id)) {
        SignalAudioManager.AudioDevice.BLUETOOTH -> return true
        SignalAudioManager.AudioDevice.EARPIECE,
        SignalAudioManager.AudioDevice.SPEAKER_PHONE,
        SignalAudioManager.AudioDevice.WIRED_HEADSET -> return false
        SignalAudioManager.AudioDevice.NONE -> Unit
      }
    }

    return if (sdkInt >= 31) {
      val platformType = callActions.getPlatformCommunicationDeviceType()
      platformType != null && isBluetoothCommunicationDeviceType(platformType, sdkInt)
    } else {
      callActions.isLegacyBluetoothScoOn()
    }
  }

  private inner class WakeLockScheduler : FlipHingeStateMachine.Scheduler {
    override fun schedule(delayMs: Long, action: () -> Unit): FlipHingeStateMachine.Cancellable {
      val token = Any()
      activeTimerToken = token
      wakeLock.acquire(DEBOUNCE_WAKE_LOCK_TIMEOUT_MS)

      val cancellable = delegateScheduler.schedule(delayMs) {
        try {
          action()
        } finally {
          if (activeTimerToken === token) {
            activeTimerToken = null
            wakeLock.release()
          }
        }
      }

      return FlipHingeStateMachine.Cancellable {
        cancellable.cancel()
        if (activeTimerToken === token) {
          activeTimerToken = null
          wakeLock.release()
        }
      }
    }
  }

  private class CoroutineExecutorScheduler(
    private val scope: CoroutineScope
  ) : FlipHingeStateMachine.Scheduler {
    override fun schedule(delayMs: Long, action: () -> Unit): FlipHingeStateMachine.Cancellable {
      val job = scope.launch {
        delay(delayMs)
        action()
      }
      return FlipHingeStateMachine.Cancellable { job.cancel() }
    }
  }

  private class AndroidDebounceWakeLock(
    private val context: Context
  ) : DebounceWakeLock {
    private val wakeLock: PowerManager.WakeLock? by lazy {
      ServiceUtil.getPowerManager(context)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
        setReferenceCounted(false)
      }
    }

    @Synchronized
    override fun acquire(timeoutMs: Long) {
      try {
        wakeLock?.acquire(timeoutMs)
      } catch (e: RuntimeException) {
        Log.w(TAG, "Unable to acquire debounce wake lock", e)
      }
    }

    @Synchronized
    override fun release() {
      try {
        if (wakeLock?.isHeld == true) {
          wakeLock?.release()
        }
      } catch (e: RuntimeException) {
        Log.w(TAG, "Unable to release debounce wake lock", e)
      }
    }
  }

  @VisibleForTesting
  internal class DefaultCallActions(
    private val context: Context,
    private val signalCallManager: SignalCallManager
  ) : CallActions {
    override fun hasRecordAudioPermission(): Boolean {
      return Permissions.hasAll(context, Manifest.permission.RECORD_AUDIO)
    }

    override fun isKeyguardLocked(): Boolean {
      return ServiceUtil.getKeyguardManager(context)?.isKeyguardLocked == true
    }

    override fun acceptCall(answerWithVideo: Boolean) {
      signalCallManager.acceptCall(answerWithVideo)
    }

    override fun openCallScreenForAnswering() {
      try {
        context.startActivity(
          CallIntent.Builder(context)
            .withAddedIntentFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .withAction(CallIntent.Action.SHOW_ANSWERING)
            .build()
        )
      } catch (e: Exception) {
        Log.w(TAG, "Unable to open the call screen", e)
      }
    }

    override fun promptForMicrophonePermissionToAnswer() {
      ActiveCallManager.promptToOpenCallScreen(
        context,
        R.string.CallNotificationBuilder__to_answer_this_call_allow_signal_access_to_your_microphone,
        answerCall = true
      )
    }

    override fun localHangup() {
      signalCallManager.localHangup()
    }

    override fun getTelecomActiveAudioDevice(recipientId: RecipientId): SignalAudioManager.AudioDevice {
      return AndroidTelecomUtil.getActiveAudioDevice(recipientId)
    }

    override fun getPlatformCommunicationDeviceType(): Int? {
      return if (Build.VERSION.SDK_INT >= 31) {
        AppDependencies.androidCallAudioManager.communicationDevice?.type
      } else {
        null
      }
    }

    override fun isLegacyBluetoothScoOn(): Boolean {
      return AppDependencies.androidCallAudioManager.isBluetoothScoOn
    }
  }
}
