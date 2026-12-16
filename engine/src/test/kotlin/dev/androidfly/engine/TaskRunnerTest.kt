package dev.androidfly.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TaskRunnerTest {
    private val settings = AppInfo("Settings", "com.android.settings")
    private val launch = Screen("home", emptyList(), 1)
    private val display = Element(1, listOf("Display & touch"), Box(22, 90, 820, 180), clickable = true)
    private val main = Screen(settings.packageName, listOf(display), 2)
    private val panel = main.copy(elements = listOf(display.copy(labels = listOf("Brightness"))), windowId = 3)
    private val request = Task.Local(listOf(Step.Open("Settings"), Step.Tap("Display")))

    private inner class Phone(var screen: Screen = launch) : Driver {
        val actions = mutableListOf<Action>()
        var dispatch: (Action) -> Execution = { action ->
            screen = when (action) {
                is Action.Open -> main
                is Action.Tap -> panel
                is Action.Type -> screen.copy(elements = listOf(action.target.copy(value = action.value, focused = true)))
                else -> launch
            }
            Execution.Applied
        }
        override fun installedApps() = listOf(settings)
        override fun isHomePackage(packageName: String) = packageName == launch.packageName
        override fun observe() = screen
        override suspend fun perform(expected: Screen, action: Action): Execution {
            if (action !is Action.Open && expected != screen) return Execution.Stale
            actions.add(action)
            return dispatch(action)
        }
    }

    @Test fun opensAndReReadsTheActualAppBeforeMatching() = runTest {
        val phone = Phone()
        val runner = TaskRunner(this, phone, "self")
        runner.start(request)
        advanceUntilIdle()
        assertEquals(listOf(Action.Open(settings), Action.Tap(display)), phone.actions)
        assertEquals(panel, phone.screen)
        assertEquals(Phase.DONE, runner.state.value.phase)
        assertEquals(2, runner.state.value.steps.size)
        assertNull(runner.state.value.highlight)
    }

    @Test fun selectedTabWithoutClickActionSatisfiesAnExactTapIncludingAliases() = runTest {
        val tab = display.copy(labels = listOf("Stopwatch"), selected = true, clickable = false)
        val other = display.copy(id = 2, labels = listOf("Stopwatch settings"))
        val phone = Phone(main.copy(elements = listOf(tab, other)))
        val runner = TaskRunner(this, phone, "self")
        runner.start(Task.Local(listOf(Step.Tap("Stopwatch"), Step.Tap("秒表"), Step.Tap("stop watch"))))
        advanceUntilIdle()
        assertEquals(Phase.DONE, runner.state.value.phase)
        assertTrue(phone.actions.isEmpty())
        assertEquals(listOf("Already selected “Stopwatch”", "Already selected “秒表”", "Already selected “stop watch”"), runner.state.value.steps)
    }

    @Test fun ambiguousOrPartialNonClickableSelectionCannotSatisfyATap() = runTest {
        val tab = display.copy(labels = listOf("One option"), selected = true, clickable = false)
        val phone = Phone(main.copy(elements = listOf(tab)))
        val runner = TaskRunner(this, phone, "self")
        runner.start(Task.Local(listOf(Step.Tap("One"))))
        advanceUntilIdle()
        assertEquals(Phase.FAILED, runner.state.value.phase)
        phone.screen = main.copy(elements = listOf(tab, tab.copy(id = 2, clickable = true)))
        runner.start(Task.Local(listOf(Step.Tap("One option"))))
        advanceUntilIdle()
        assertEquals(Phase.FAILED, runner.state.value.phase)
        assertTrue(phone.actions.isEmpty())
    }

    @Test fun aLaunchThatNeverAppearsDoesNotContinue() = runTest {
        val phone = Phone().apply { dispatch = { Execution.Applied } }
        val runner = TaskRunner(this, phone, "self")
        runner.start(request)
        advanceUntilIdle()
        assertEquals(listOf(Action.Open(settings)), phone.actions)
        assertEquals(Phase.FAILED, runner.state.value.phase)
        assertTrue(runner.state.value.steps.isEmpty())
    }

    @Test fun waitAndPointDoNotInjectTouches() = runTest {
        val phone = Phone()
        val runner = TaskRunner(this, phone, "self")
        runner.start(Task.Local(listOf(Step.WaitFor("Display"), Step.Point("Display"))))
        advanceTimeBy(1000)
        phone.screen = main
        runner.screenChanged()
        advanceUntilIdle()
        assertTrue(phone.actions.isEmpty())
        assertEquals(Phase.DONE, runner.state.value.phase)
        assertEquals(display.bounds, runner.state.value.highlight)
    }

    @Test fun pauseBlocksInjectionAndResumeRequiresTheOriginalTarget() = runTest {
        val phone = Phone(main)
        val runner = TaskRunner(this, phone, "self")
        runner.start(Task.Local(listOf(Step.Tap("Display"))))
        advanceTimeBy(440)
        runner.pause()
        advanceTimeBy(20_000)
        assertEquals(Phase.PAUSED, runner.state.value.phase)
        assertTrue(phone.actions.isEmpty())
        phone.screen = panel
        runner.resume()
        advanceUntilIdle()
        assertEquals(Phase.FAILED, runner.state.value.phase)
        assertTrue(phone.actions.isEmpty())
    }

    @Test fun stopWhilePausedNeverContinues() = runTest {
        val phone = Phone()
        val runner = TaskRunner(this, phone, "self")
        runner.start(request)
        advanceTimeBy(410)
        runner.pause()
        runner.stop()
        runner.resume()
        advanceUntilIdle()
        assertTrue(phone.actions.isEmpty())
        assertEquals(Phase.STOPPED, runner.state.value.phase)
    }

    @Test fun replacingAnInstructionCancelsThePreviousPlan() = runTest {
        val phone = Phone(main)
        val runner = TaskRunner(this, phone, "self")
        runner.start(request)
        advanceTimeBy(400)
        runner.start(Task.Local(listOf(Step.Back)))
        advanceUntilIdle()
        assertEquals(listOf(Action.Back), phone.actions)
    }

    @Test fun unexpectedAppCannotReceiveFollowingSteps() = runTest {
        val phone = Phone(main)
        phone.dispatch = {
            phone.screen = main.copy(packageName = "other.app")
            Execution.Applied
        }
        val runner = TaskRunner(this, phone, "self")
        runner.start(Task.Local(listOf(Step.Tap("Display"), Step.Tap("Display"))))
        advanceUntilIdle()
        assertEquals(Phase.FAILED, runner.state.value.phase)
        assertEquals(1, phone.actions.size)
    }

    @Test fun stopDuringModelPlanningWinsEvenIfTheProviderDoesNotCancel() = runTest {
        val phone = Phone(main)
        val runner = TaskRunner(this, phone, "self")
        val reply = CompletableDeferred<Decision>()
        runner.start(Task.Assisted("select display", { withContext(NonCancellable) { reply.await() } }, "model.test"))
        advanceUntilIdle()
        assertEquals(Phase.REVIEW, runner.state.value.phase)
        runner.approve()
        advanceTimeBy(500)
        runner.stop()
        reply.complete(Decision.Act(Action.Tap(display)))
        advanceUntilIdle()
        runner.approve()
        assertEquals(Phase.STOPPED, runner.state.value.phase)
        assertTrue(phone.actions.isEmpty())
    }

    @Test fun localSensitiveActionRequiresSingleApprovalAndCancelsOnChange() = runTest {
        val send = display.copy(labels = listOf("Send"))
        val chat = main.copy(elements = listOf(send))
        val phone = Phone(chat)
        val runner = TaskRunner(this, phone, "self")
        repeat(2) { index ->
            runner.start(Task.Local(listOf(Step.Tap("Send"))))
            advanceUntilIdle()
            assertTrue(phone.actions.isEmpty())
            assertEquals(Phase.REVIEW, runner.state.value.phase)
            if (index == 0) phone.screen = panel
            runner.approve()
            advanceUntilIdle()
            if (index == 0) {
                assertTrue(phone.actions.isEmpty())
                assertEquals(Phase.FAILED, runner.state.value.phase)
                phone.screen = chat
            }
        }
        assertEquals(listOf(Action.Tap(send)), phone.actions)
        assertEquals(Phase.DONE, runner.state.value.phase)
    }

    @Test fun rejectingSecretAndAmbiguousTargets() = runTest {
        val phone = Phone(main)
        val runner = TaskRunner(this, phone, "self")
        for (controls in listOf(
            listOf(display, display.copy(id = 2)),
            listOf(display.copy(password = true)),
            listOf(display.copy(enabled = false)),
            listOf(display, display.copy(id = 2, editable = true, labels = listOf("Verification code"))),
        )) {
            phone.screen = main.copy(elements = controls)
            runner.start(Task.Local(listOf(Step.Tap("Display"))))
            advanceUntilIdle()
            assertEquals(Phase.FAILED, runner.state.value.phase)
            assertTrue(phone.actions.isEmpty())
        }
    }

    @Test fun modelNeedsConsentForEachAppAndCannotSeeFieldContents() = runTest {
        val field = display.copy(editable = true, value = "private text", labels = listOf("Search"))
        val phone = Phone(launch.copy(elements = listOf(field)))
        val seen = mutableListOf<ModelRequest>()
        val runner = TaskRunner(this, phone, "self")
        runner.start(Task.Assisted("open the settings", {
            seen.add(it)
            if (seen.size == 1) Decision.Act(Action.Open(settings)) else Decision.Done("Ready")
        }, "example.test"))
        advanceUntilIdle()
        assertTrue(seen.isEmpty())
        assertEquals(Phase.REVIEW, runner.state.value.phase)
        runner.approve()
        advanceUntilIdle()
        assertNull(seen.single().screen.elements.single().value)
        assertEquals(Phase.REVIEW, runner.state.value.phase)
        assertTrue(runner.state.value.review!!.contains("Settings"))
        runner.approve()
        advanceUntilIdle()
        assertEquals(2, seen.size)
        assertEquals("Ready", runner.state.value.message)
        assertEquals(listOf("open"), seen.last().history)
    }

    @Test fun liveSearchVerifiesTheEnteredValueWithoutSavingItInTheStepLog() = runTest {
        val field = display.copy(editable = true, labels = listOf("Search settings"))
        val phone = Phone(main.copy(elements = listOf(field)))
        val runner = TaskRunner(this, phone, "self")
        runner.start(Task.Local(listOf(Step.Search("dark mode"))))
        advanceUntilIdle()
        assertEquals(listOf(Action.Type(field, "dark mode")), phone.actions)
        assertEquals(Phase.DONE, runner.state.value.phase)
        assertFalse("dark mode" in runner.state.value.toString())
    }

    @Test fun lockDuringPreviewPreventsInput() = runTest {
        var allowed = true
        val phone = Phone(main)
        val runner = TaskRunner(this, phone, "self") { allowed }
        runner.start(Task.Local(listOf(Step.Tap("Display"))))
        advanceTimeBy(550)
        allowed = false
        advanceUntilIdle()
        assertTrue(phone.actions.isEmpty())
        assertEquals(Phase.FAILED, runner.state.value.phase)
    }

    @Test fun recognizesDelegatedSettingsSearchButRejectsAThirdPartyField() = runTest {
        val search = display.copy(labels = listOf("Search settings"))
        val field = search.copy(id = 6, editable = true, focused = true)
        for (destination in listOf("com.google.android.settings.intelligence", "com.android.settings.intelligence", "other.app")) {
            val phone = Phone(main.copy(elements = listOf(search)))
            phone.dispatch = { action ->
                phone.screen = when (action) {
                    is Action.Tap -> Screen(destination, listOf(field), 4)
                    is Action.Type -> phone.screen.copy(elements = listOf(field.copy(value = action.value)))
                    else -> error("Unexpected action")
                }
                Execution.Applied
            }
            val runner = TaskRunner(this, phone, "self")
            runner.start(Task.Local(listOf(Step.Search("battery"))))
            advanceUntilIdle()
            val trusted = destination != "other.app"
            assertEquals(if (trusted) Phase.DONE else Phase.FAILED, runner.state.value.phase)
            assertEquals(if (trusted) 2 else 1, phone.actions.size)
        }
    }

    @Test fun keyboardDismissalVerifiesSubmitAndAnUnchangedScreenDoesNot() = runTest {
        val field = display.copy(labels = listOf("Search"), editable = true, focused = true, canSubmit = true)
        for (dismissed in listOf(true, false)) {
            val phone = Phone(main.copy(elements = listOf(field), keyboardVisible = true))
            phone.dispatch = {
                phone.screen = phone.screen.copy(keyboardVisible = !dismissed)
                Execution.Applied
            }
            val runner = TaskRunner(this, phone, "self")
            runner.start(Task.Local(listOf(Step.Submit)))
            advanceUntilIdle()
            assertEquals(if (dismissed) Phase.DONE else Phase.FAILED, runner.state.value.phase)
        }
    }

    @Test fun homeRequiresTheActualLauncher() = runTest {
        for (destination in listOf(main, launch)) {
            val phone = Phone(main)
            phone.dispatch = { phone.screen = destination; Execution.Applied }
            val runner = TaskRunner(this, phone, "self")
            runner.start(Task.Local(listOf(Step.Home)))
            advanceUntilIdle()
            assertEquals(if (destination == launch) Phase.DONE else Phase.FAILED, runner.state.value.phase)
        }
    }

    @Test fun remoteViewDoesNotExposeCopiedFieldValues() {
        val field = display.copy(id = 2, labels = listOf("Search"), editable = true, value = "private query")
        val echo = display.copy(labels = listOf("Result for Private Query", "Unrelated"))
        val redacted = main.copy(elements = listOf(field, echo)).forModel()
        assertNull(redacted.elements.first().value)
        assertEquals(listOf("Unrelated"), redacted.elements.last().labels)
    }

    @Test fun stoppingAtConsentClosesTheSessionWithoutSharing() = runTest {
        var closed = 0
        val phone = Phone(main)
        val runner = TaskRunner(this, phone, "self")
        runner.start(Task.Assisted("read the screen", { error("No consent") }, "model.test") { closed++ })
        advanceUntilIdle()
        runner.stop()
        runner.approve()
        advanceUntilIdle()
        assertEquals(1, closed)
        assertTrue(phone.actions.isEmpty())
        assertEquals(Phase.STOPPED, runner.state.value.phase)
    }

    @Test fun modelRepliesIncludeThePriorQuestionAndTypeReviewShowsTheProposedText() = runTest {
        val field = display.copy(editable = true, focused = true, value = "old contents")
        val phone = Phone(main.copy(elements = listOf(field)))
        val requests = mutableListOf<ModelRequest>()
        val runner = TaskRunner(this, phone, "self")
        runner.start(Task.Assisted("enter a city", { request ->
            requests += request
            when (requests.size) {
                1 -> Decision.Ask("Which city?")
                2 -> Decision.Act(Action.Type(request.screen.elements.single(), "Shanghai"))
                else -> Decision.Done("Typed the city.")
            }
        }, "model.test"))
        advanceUntilIdle()
        runner.approve()
        advanceUntilIdle()
        assertEquals(Phase.ASKING, runner.state.value.phase)
        runner.answer("Shanghai")
        advanceUntilIdle()
        assertEquals("Which city?", requests.last().previousQuestion)
        assertTrue(requests.last().goal.contains("Shanghai"))
        assertFalse(requests.last().goal.contains("Which city?"))
        assertEquals(Phase.REVIEW, runner.state.value.phase)
        assertTrue(runner.state.value.review!!.contains("Shanghai"))
        assertFalse(runner.state.value.review!!.contains("old contents"))
        assertTrue(phone.actions.isEmpty())
        runner.approve()
        advanceUntilIdle()
        assertEquals(Phase.DONE, runner.state.value.phase)
        assertEquals(Action.Type(field, "Shanghai"), phone.actions.single())
    }

    @Test fun evenAnOpenDecisionIsDiscardedWhenTheAppChangesDuringPlanning() = runTest {
        val phone = Phone(main)
        val runner = TaskRunner(this, phone, "self")
        runner.start(Task.Assisted("open settings", {
            phone.screen = launch
            Decision.Act(Action.Open(settings))
        }, "model.test"))
        advanceUntilIdle()
        runner.approve()
        advanceUntilIdle()
        assertEquals(Phase.FAILED, runner.state.value.phase)
        assertTrue(phone.actions.isEmpty())
    }
}
