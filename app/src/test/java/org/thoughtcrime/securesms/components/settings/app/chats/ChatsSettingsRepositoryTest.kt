/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.chats

import android.app.Application
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testutil.SignalStoreRule

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ChatsSettingsRepositoryTest {

  @get:Rule
  val signalStore = SignalStoreRule()

  @Test
  fun `flip to answer and end calls defaults to true and is included in backup keys`() {
    assertThat(ChatsSettingsRepository.isFlipToAnswerAndEndCallsEnabled()).isTrue()
    assertThat(SignalStore.settings.isFlipToAnswerAndEndCallsEnabled).isTrue()
    assertThat(SignalStore.settings.keysToIncludeInBackup).contains(SettingsValues.FLIP_TO_ANSWER_AND_END_CALLS)
  }

  @Test
  fun `setFlipToAnswerAndEndCallsEnabled persists updates and emits to flow`() = runTest {
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    val emissions = mutableListOf<Boolean>()
    backgroundScope.launch(dispatcher) {
      SignalStore.settings.isFlipToAnswerAndEndCallsEnabledFlow.toList(emissions)
    }

    ChatsSettingsRepository.setFlipToAnswerAndEndCallsEnabled(false)
    assertThat(ChatsSettingsRepository.isFlipToAnswerAndEndCallsEnabled()).isFalse()
    assertThat(SignalStore.settings.isFlipToAnswerAndEndCallsEnabled).isFalse()

    ChatsSettingsRepository.setFlipToAnswerAndEndCallsEnabled(true)
    assertThat(ChatsSettingsRepository.isFlipToAnswerAndEndCallsEnabled()).isTrue()
    assertThat(SignalStore.settings.isFlipToAnswerAndEndCallsEnabled).isTrue()

    assertThat(emissions).containsExactly(true, false, true)
  }
}
