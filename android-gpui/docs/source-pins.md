# Source-text pins

Some JVM tests read the app's source as text and check that a call, a string or an order
of calls is there. They are called *pins* here. A pin can only say that some text is
present. It cannot say that the app behaves well, it breaks when code is renamed, and it
passes when the text is there but never runs. This file lists every pin that is left, what
should replace it, and what each earlier cleanup did with the ones it removed.

The rules for new tests are in [TESTING.md](../TESTING.md#source-text). In short:

- New behaviour gets a test on the class that decides it, not a pin.
- Migrated pins read source only through `testing/SourceText`, so
  `grep -rn 'SourceText\.' app/src/test` finds them, and each has a comment above it that
  points to its section below.
- `SourceText` reads Java without its comments (outside string and char literals), so a pin
  matches only code that runs: commented-out wiring fails it, and rewording a comment never
  does (`testing/SourceTextTest`). It does not understand Java text blocks (`"""`); the app has
  none today, and the first one needs `SourceText` taught them.
- Pins not yet migrated still use `TerminalSource` or their own readers
  (`Files.readAllBytes` on a source path). They are listed in the last section,
  [Not yet migrated](#not-yet-migrated).

A pin is retired in one of three ways:

- **(a) behaviour.** Move the logic out of the activity or view into a small pure class,
  and test that class.
- **(b) rule.** A property of every line of the codebase (an API level, a call that is never
  made) is lint, not a test of one screen. It lives in `SourceRulesTest`.
- **(c) removed.** The pin is deleted when it only checks wiring or code layout that another
  test already covers. The entry below names that other test.

## Rules (b): `SourceRulesTest`

| Rule | From |
| --- | --- |
| `noJavaLibraryCallNewerThanMinSdk29` | `ApiLevelTest` |
| `stateDescriptionIsGuardedForApi29` | `ApiLevelTest` |
| `theAppSourcesMakeNoToastsOrSnackbars`, `thePopupRuleCatchesTheUsualSpellings` | `NoPopupsTest` |
| `theGpuiViewFadesNoElement` (ui.rs) | `OfflineNeverDimsTest` |
| `theTerminalAndHomeSetNoAlphaButTheListed` | `OfflineNeverDimsTest` |
| `theLinkPathOpensNoDialogScrimOrOverlay` | `OfflineNeverDimsTest` |

## Retired

| Was | Now |
| --- | --- |
| `FolderListingTest.backReturnsToTheFolderAndAFreshOpenForgetsTheWalk` | (a) `FileTrail` holds the file page's walk: `FileTrailTest` (Back newest first, a fresh open forgets, a deep walk keeps its newest 32). `RefFilesTest.aFolderListingIsReadLiveAndNeverKept` (a listing is never kept). Call sites still pinned, wiring, needs a device test: the pager's use of the trail (`FolderListingTest.thePagerKeepsTheFolderAnEntryOpensFromAndAFreshOpenForgetsTheWalk`) and the activity's Back (`FolderListingTest.systemBackStepsOutOfAFoldersEntryFirst`). |
| `FilePagerDismissTest.anotherMachinesDocIsKeptWithItsMachineAndOpensFromThatCopyOffline` | (a) `DocReads.live` keeps a live read with the machine it is given; `DocReads.kept` opens that machine's copies offline. `DocReadsTest`, with a real `RefFiles`. Call site still pinned, wiring, needs a device test: the activity picks the doc's own machine's mirror and binding (`DocReadsTest.theActivityReadsAndKeepsByTheDocsOwnMachine`). |
| `FilePagerDismissTest.itMovesVerticallyAndAnotherMachinesFileReadsThroughThatMachine` | Split: the slide and the cover's panel stay a pin (`FilePagerDismissTest.itMovesVerticallyAndTheCoversPanelComesBackAsItWas`). The read through another machine: `DocReadsTest.theMirrorReadsThroughItsFirstPane`, and its call site in `DocReadsTest.theActivityReadsAndKeepsByTheDocsOwnMachine`. |
| `HostSamplingTest.aHiddenMachinesChangeNeverRebuildsTheRail` | (a) `HostSampling.Reply` reads a mirror's poll (unchanged, closed, empty, a new list with its revision) and says whether it rebuilds the rail; `HostSampling.nextPoll` times the next read. Tested in `HostSamplingTest`. Call site still pinned, wiring, needs a device test: the poll's deadline and the one guarded invalidation (`HostSamplingTest.thePollUsesTheCadenceAndOnlyAShownListRebuildsTheRail`), and the signature loop (`HostSamplingTest.theRailsSignatureSkipsMachinesItDoesNotShow`). |
| `RailArrivalTest.cachedRowsNeverForceTheirIdOnASwitch` | (a) `RailArrival.Waiting` takes a rail tap (a live row switches with its id; a cached one switches without it and waits) and hands the waiting tap back once, to its own machine's first list. Tested in `RailArrivalTest`. Call site still pinned: `RailArrivalTest.theRailsSwitchesGoThroughTheWaitingTap`. |
| `RefusedAttachTest.aFileReadOnAClosedSessionIsAnAnswerNotACrash` | (a) `FileRead.through` makes every `file.read` (the terminal's, the prefetch's, another machine's) and turns a session's failure into a reply by kind. `FileReadTest` throws a closed, a busy and a plain failure through it. |
| `MdTextTest.thePanelOpensAFileOnTheMachineItsTextCameFrom` | (a) `MdText.tap` sends a tapped link to Tasks (a bead), to the file on the machine the text came from (a path), or to the browser; `MdTextTest` taps each kind. Call site still pinned, wiring, needs a device test: the panel renders with the text's machine and its taps reach `openBead`, `openFile` and `openLink` unchanged (`MdTextTest.thePanelsLinksCarryTheMachineTheTextCameFrom`). |
| `CoverPageTest.theEdgeOpensItOnTheCoverAndThePageTakesOnlyClearlySidewaysDrags`, the dismiss claim | (a) `WorkPanelLayout.coverPageClaims`: rightward past the slop, clearly sideways, nothing selected (asked last); `CoverPageTest.thePageClaimsOnlyAClearlySidewaysRightwardDragWithNothingSelected`. The call site stays in the same pin. |
| `OpTimingTest.theUsageLookIsTimed` | (a) `UsageFeed.asked` makes one look and answers by kind, timed from the queue, keeping only a reply with accounts; `UsageFeedTest` asks it with a fake look and clock (data, no accounts, switched, busy, unreachable, a missing library) and checks the timing line never carries the reply. Call site still pinned, wiring, needs a device test: `UsageFeedTest.theFeedAsksThroughAskedAndLogsItsTimingNeverItsReply`. |
| `EdgeStripTest.noWorkButtonAndTheEdgeYieldsToAGestureWithAnOwner`, the rail's pull | (a) `EdgeStrip.opensRail`: from the left half, no other owner, clearly sideways, 24 dp from the strip or 60 dp from further in. `EdgeStripTest` (+3). The call site, with what owns the gesture, stays in the same pin. |
| `HostPickTest.everySwitchsEndRunsTheWaitingPickAndPinsOpenFromAnyState`, the pick's and the failure's decisions | (a) `HostPick.now` (a switch in flight holds every pick, then the machine on screen, then trust, and only then is the network asked) and `HostPick.failed` (dropped, refused, or shown from the cache); `HostPickTest` (+2). The calls and every end's waiting pick stay in the same pin. |
| `FleetTreeTest.theRailDrawsNamedGroupsAfterTheDeaconAndBeforeTheRepositories` | (a) `FleetTree.sections`: named groups, repositories, then Outside git and Other agents when they hold anything, with their headings, counts ("!" for a blocked one) and folds; `FleetTreeTest` (+2). Call site still pinned: `FleetTreeTest.theRailDrawsTheSectionsAfterTheDeacon` (the sections after the Deacon). `FleetReposTest` and `FleetSidebarTest` keep their names and now pin both views' use of `sections`. |
| `KbTalkRound2Test.attachIsStillReachableFromTheMenuWhenTheLineHasNoRoomForImg` | (a) `MoreMenu.items` offers Attach image whenever the activity has an attach target: a ready Herdr pane (not a raw shell) whose terminal is an agent, so the image's path goes to that agent's composer (`MoreMenuTest.attachAndReconfirmShowOnlyWhenTheyCanBeUsed`). Call site still pinned: `MoreMenuTest.theMenuIsBuiltFromItsItemsAndEachRunsItsAction` (the activity asks `attachTarget()`, and Attach runs `showAttachSources`). |
| `HiddenPanelTest.theMenuOffersItUnfoldedToo` | (a) `MoreMenu.items` offers the panel for every pane, its words by whether it shows (`MoreMenuTest.aPaneOffersPanesUsageAndThePanelAndANavigationOneHostsAndGestures`). Call site still pinned: `MoreMenuTest.theMenuIsBuiltFromItsItemsAndEachRunsItsAction` (every entry the model returns is added, on any screen; whether it shows, by cover or split; its toggle). |
| `ToolbarTest.theBarIsOneLayoutAndItsMenuStartsWithSpacesAndPanes`, the menu part (Spaces & panes added before the navigation entries, so it sorts first) | (a) The entries' orders, as the menu shows them: `MoreMenuTest.theMenuShowsSpacesAndPanesFirstThenHostsReconfirmBesideViewAndThePanelAfterUsage` (sorted by order, ties as added) and `everyEntrysOrderIsAValidMenuOrder`. Call site still pinned: `MoreMenuTest.theMenuIsBuiltFromItsItemsAndEachRunsItsAction`. The rest of the test (the bar's layout) stays a pin. |
| `UsageModelTest.theMenuOffersUsageOnlyWithHerdrAndAsksTheSameMachine`, the menu part (Usage added unless a raw shell, with `ic_bar_usage`) | (a) `MoreMenuTest.aRawShellOffersOnlyItsOwn` (no Usage in a raw shell), `aPaneOffersPanesUsageAndThePanelAndANavigationOneHostsAndGestures` (its words) and `eachEntryHasItsIconAndTheRestNone` (its icon). Call site still pinned: `MoreMenuTest.theMenuIsBuiltFromItsItemsAndEachRunsItsAction` (each entry's icon set and tinted). The rest of the test (the sheet asks the machine on screen) stays a pin. |
| `HeldScrollEntryTest.theEntryScrollsTheHeldFrameWhenNoPaneIsOpen` | (a) `HeldScrollEntryTest.withNoPaneOpenEveryStepScrollsTheHeldFrame`, through `HeldScroll.entry` with a fake `Screen`. |
| `HeldScrollEntryTest.theEntryScrollsAClosedPanesHeldFrame` | (a) `HeldScrollEntryTest.aClosedPanesStepsScrollItsHeldFrame`. |
| `KbTalkRound2Test.aPaneSwitchTakesThePartialOutOfTheOldDraftAndTheFinalLandsOnceNotWithIt`, the error's words (`DictationRouting` names `lastPartial`) | (a) `DictationRoutingTest.anErrorAfterAPaneSwitchLandsTheLastWordsHeardInTheirOwnPaneOnce`: after a switch, an error lands the last words heard in their own pane's draft, once, after what was there, and says where; nothing heard adds nothing; with the same pane id on two computers, into the one it was spoken on. Still pinned, wiring: the switch's own part (the partial leaves the old draft), now exact for both of its branches (`KbTalkRound3Test.switchingAwayWhileListeningTakesThePartialOutOfTheOriginalDraft`); the bar appending the words to the host and pane they are handed, and the activity always naming a pane (`KbTalkRound2Test.aLateFinalOrRecoveredWordsLandInTheDraftTheyWereSpokenFor`). |
| `KbTalkRound2Test.aSessionAndItsEnterAreBoundToTheOwnerOfTheDraftNotJustThePaneId` (`DictationRouting` names `sessionOwner`, `drafts.owner()`, `enterFor(`) | (a) `KbTalkRound2NewApiTest.enterOnAnotherPaneNeverWaitsOnTheOldPanesSession` (an Enter waits only in the session's own pane) and `theSameIdOnAnotherHostIsAnotherPane` (the owner is host and pane); a late final's own host is `KbTalkRound3Test.aLateFinalNeverLandsInAnotherHostsDraftOfTheSamePaneId`. Still pinned, wiring: the bar's Enter asks `enterFor` (never `onEnter`) and a session's listener is registered with the pane it starts in (`KbTalkRound2Test.theBarsEnterAndDictationStartGoThroughTheOwnerAwareRouting`). |
| `PanelModelTest.theActivityPlacesThePanelAndRoutesBackTypingAndQuotes`, the read gate (`syncReads();` before `if (inFlight \|\| paused \|\| host.typing()) return;`) | (a) `BeadReads` picks the bead the panel reads alone and takes its answer: none while one is out, paused, typing, off a project's Tasks or without a usable connection; open beads the mirror lacks when stale or maybe stale (confirmed), then beads in view read ahead, each once while the panel shows this machine (a saved-host change clears that, closing and opening a bead does not), a stale one again when its store moved; each bead's age read after its lookups; a failed, empty-handed or too-large answer waits (`ReadBackoff`, bounded without ever dropping a running wait), open or in view; an answer for another machine or connection than the one on screen when it comes back is dropped. `BeadReadsTest`, with a scripted transport and fake clocks. Call site still pinned, verbatim: the same test (`step()`, `beadsKept`, `beadKey`, `storeFp`, `readBead`'s request and its hand-back, the host-change block, the opens, the error's retry, the activity's `liveConnection`). |
| `TasksLookTest.keptBeadsDrawFirstAndAnEmptyReadEndsTheSkeleton` | (a) `PanelModel.TaskStores` holds the Tasks tab's stores: a loading mirror leaves the skeleton, and after an answer keeps what was taken; any answer (empty, kept or failed) ends it, kept beads older than `BEADS_AGE_SHOWN_MS` say their age, its signature changes with each, and `forget` goes back to the skeleton (`TasksLookTest.theTasksSkeletonEndsWithTheFirstAnswerAndKeptBeadsSayTheirAge`, `aLoadingMirrorAfterAnAnswerKeepsTheStoresTheirAgeAndError`, `theAgeIsReadAfterTheStoresAreTakenAndOnlyForAKeptRead`). Call sites still pinned: `TasksLookTest.tasksTakesTheKeptMirrorBeforeDrawingAndRedrawsOnIt`. |
| `FocusByUseTest.onlyAHerdrSessionOnScreenReportsUse` | (a) `GpuiLaunch.Session.reportsUse`: only a Herdr session that has started, never a raw shell or none (`FocusByUseTest.onlyAStartedHerdrSessionReportsUse`). Call site still pinned, verbatim: `FocusByUseTest.aUseIsReportedByTheSessionsRule`. |
| `HeldScrollEntryTest.theEntryScrollsTheHeldFrameWhileAReconnectAttaches` | (a) `HeldScrollEntryTest.aReconnectNotYetAttachedScrollsTheHeldFrame`. |
| `HeldScrollEntryTest.theEntryScrollsALivePaneThroughItsSession` | (a) `HeldScrollEntryTest.aLivePaneScrollsThroughItsSession`. |
| `HeldScrollEntryTest.theEntryScrollsALivePaneInDoubtOnThePhoneOnly` | (a) `HeldScrollEntryTest.aLivePaneInDoubtScrollsOnThePhoneOnlyAndAHeldOneStaysHeld`. |
| `OfflineNeverDimsTest.aHeldFramesScrollReachesTheHeldFrame` | (a) The routing: `HeldScrollEntryTest` (8) runs drags and flings through `HeldScroll.entry` for every pane state, a pane that changes mid-fling, and a step nothing takes. Call site still pinned, wiring, needs a device test: `requestScroll` is only `return HeldScroll.entry(scrollScreen, lines);`, the screen's sinks, and the drag's and the fling's calls (`HeldScrollEntryTest.theActivityForwardsTheDragsAndTheFlingsStepsUnchanged`). |
| `ErrorWordsTest.theRailAndHomeSayItByKind`, the part about `OpTiming.reason` | (a) `ErrorWordsTest.aFailedOpsReasonIsItsKindsWordsNeverItsMessage` calls `OpTiming.reason` with a failure whose message holds a secret. |
| `AttachRound3NewApiTest`, `AttachRound4..6Test` | Merged by class: draft tests into `ComposerDraftsTest`, URI tests into `ShareUrisTest`, share tests into the new `SharedImagesTest`. Their pins went into `attach/PasteWiringTest` unchanged. |
| `AgentFooterPreferenceTest`'s `Proxy`, and reflection on `PendingClip`'s constructor | `testing/InMemoryPrefs`, and the test-side factory `dictation/PendingClips`. |
| `AgentNamesTest.noIdIsDrawnInTheRailOrHome`, the crumb's name and a rail row's mark and spoken state | (a) `AgentNames.crumbTitle` (the agent on screen by its rail row's name, else the pane's title, never an id) and `AgentNames.rowMark`/`rowDescription` (only a folded "!" beside the dot; the state, the second line, a folded need and the long press in words): `AgentNamesTest` (+2). The call sites and the bans of old id spellings stay in the same pin. |
| `RailDragTest.aStillFingerAtAnEdgeKeepsScrollingAndTheTargetFollows` (pinned `viewY = e.getY() - scroll.getScrollY();`, the frame's step, landing point and stop, and no `lastY`) | (a) `RailDrag.Finger` keeps the finger in the viewport's terms, unrounded: `RailDragTest.aStillFingerAtAnEdgeKeepsScrollingAndTheTargetFollows` holds a finger still at each edge through a scrolling rail (the same speed every frame, the landing point following the rows, a stop at the list's end), exactly at the top edge (still over the rail) and a subpixel above it (not), and between pixels (speed and landing unrounded). The event's path into it stays pinned, verbatim: `RailDragTest.theDragAndEachFrameAskTheFinger` (the listener registered, `onDrag`'s head through the location case with nothing ahead of the switch, no `lastY`, the exit and end, `autoScroll`'s frame, the 48 dp edge and 18 dp speed). |
| `PinnedSectionTest.theActivityWiresTheButtonTheSectionTheObserveAndTheOpen`, the open's order (`Pins.verify` before `focusRemotePane`, an ended pin `ENDED`) | (a) `PinsRail.opening`, asking a `PinsRail.Screen` in the tap's old order (the machine read again at the hello's check, the link's state last): `PinnedSectionTest.aPinOpensOnlyAsTheVeryTerminalOnTheMachineOnScreenElseOnItsOwn`. On the machine on screen (an equal key, not the same object) a listed pin is verified once and opens only on `GO`; a gone or replaced pin is refused `ENDED` with a list that fails if asked, the link open or closed; else a switch under way keeps it, its own saved host open with no machine yet waits for the hello (one said between the two reads does not), and anything else goes to its own machine. The call site stays pinned, verbatim, as wiring: `openPin` from its read of the connection to the switch to the pin's saved host, notes with words of their own compared without them, and the activity handing `rail::openPin` to `PinsRail`. Whether a switch's arrival verifies the pin is not covered (it was not before). |

### Hand-run self-tests

`android-gpui/tests/*SelfTest.java` were `main` programs compiled with raw `javac`. CI ran one of
them (`tests/run-ime.sh`). The other three ran nowhere: two no longer compiled, and the third's
font checks no longer held. They are JUnit tests now, and `tests/` is gone.

| Was | Now |
| --- | --- |
| `ImeEditorActionSelfTest` (`tests/run-ime.sh`, CI's *Host regressions*) | `dev.gpui.mobile.ImeEditorActionTest`, the same cases. |
| `GpuiDisplayOptionsSelfTest` | `GpuiDisplayOptionsTest` (+4). Its font range and floor were from before c971f940 (9 to 24 pt, floor 9); the tests use today's. |
| `RemoteProfilesSelfTest` | `RemoteProfilesTest`: trust only explicit, revisions, stale and deleted edits refused, unsafe fields refused. Dropped: default quick commands on a new profile (a new profile has none now) and the made-up Iroh endpoint (`SavedRemoteHostTest` covers Iroh profiles). |
| `GpuiBridgeSelfTest` | `TerminalBridgeTest`: shortcuts, titles, hardware characters, the shortcut tap gate, the launch grant. Dropped: `quickCommand` (gone from `GpuiTerminalProtocol`), and parsing commands and replies (`command`, `screen`, `requireAck`), which use `android.util.JsonReader` and need a device test. The grant no longer refuses the pane id `../other` (a pane id is checked for its characters only); the test refuses a space and 129 characters instead. |

The five old `HeldScrollEntryTest` cases compiled the activity's `requestScroll` and `heldFrame`
verbatim with the JDK's compiler and loaded them by reflection.

A retirement's replacement must fail on the same mutation as the pin it retires: where the
behaviour test starts below the activity's call site, that call site keeps a narrow pin, named
in *Now*.

## Pins left, by theme

Each theme is one follow-up change. *Replace with* names the behaviour test that should take
the pins' place. Where a pin checks only Android view wiring that no pure class can hold, it
says *wiring, needs a device test*: it stays as a pin, guarding against regressions, until
there is an emulator test that CI runs.

### attach

| Pins | Replace with |
| --- | --- |
| `attach/PasteWiringTest` (9): the clear's undo owner, legacy draft adoption, native paste newlines, mixed clips, the paste menu off the UI thread, paste cancelled by a pane or draft change, the upload's revision check | (a) A paste job class that owns the stamps, the mixed-clip choice and the revision check, used by both `ComposerBar` and the activity. This waits for the bar-layout work, which changes `ComposerBar`. |

### composer

| Pins | Replace with |
| --- | --- |
| `KbTalkTest.cancelStopsAndDiscardsWhatWasDictatedKeepingTheEarlierText`: the control line's Cancel tap runs `cancelDictation`, which cancels as the clear does, and is described; what the draft keeps is tested in the same test | Wiring, needs a device test (the tap's dispatch in `ComposerBar`). |
| `KbTalkRound3Test.switchingAwayWhileListeningTakesThePartialOutOfTheOriginalDraft`: `setPane`'s two switch branches, exactly: a kept session stops recording and withdraws its partial; any other dictation is cancelled, its Enter forgotten and its partial withdrawn | (a) A pane-switch decision beside `DictationRouting` (keep or cancel the session; withdraw the partial), when `ComposerBar` is reworked with the bar's layout. Where the words then land is `DictationRoutingTest`'s. |
| `KbTalkRound2Test.theBarsEnterAndDictationStartGoThroughTheOwnerAwareRouting`: `ComposerBar.enter` switches on `routing.enterFor`, nothing calls `onEnter`, and `startDictation` registers the one listener with its own pane; `KbTalkRound2Test.aLateFinalOrRecoveredWordsLandInTheDraftTheyWereSpokenFor`: the bar's `appendDictation(hostId, pane, …)` appends to that host and pane, and the activity's `setPane` gets a pane ("" for none, never null) | Wiring, needs a device test: the call sites of `DictationRouting`, whose decisions are tested in `KbTalkRound2NewApiTest` and `DictationRoutingTest`. |
| `KbTalkTest.backPutsTheKeyboardAwayFirstOnEveryScreen`, `KbTalkTest.aDownwardSwipeAlsoPutsTheKeyboardAwayOnHome` | Wiring, needs a device test: each activity's Back and Home's touch dispatch call `KeyboardHide`. |

### docs

| Pins | Replace with |
| --- | --- |
| `DocReadsTest.theActivityReadsAndKeepsByTheDocsOwnMachine`: the activity reads through the doc's own machine's mirror and keeps by its binding; `FolderListingTest.thePagerKeepsTheFolderAnEntryOpensFromAndAFreshOpenForgetsTheWalk`: the pager saves the folder before an entry's read, clears the walk before a fresh read, and restores the folder on Back | Wiring, needs a device test (the call sites of `DocReads` and `FileTrail`). |
| `FilePagerDismissTest.itMovesVerticallyAndTheCoversPanelComesBackAsItWas`: the page's vertical slide, and the cover's panel stepping aside for a file | Wiring, needs a device test: view animation and panel visibility. |
| `FolderListingTest.systemBackStepsOutOfAFoldersEntryFirst`: Back and the edge's Back ask the file page before leaving | (a) with the rest of the terminal's Back order, when it becomes one decision. |
| `BeadsLinkTest.theRailShowsNoBeads` | Wiring, needs a device test, or (b) if it should hold for the whole app. |
| `MdTextTest.thePanelsLinksCarryTheMachineTheTextCameFrom`: the panel renders with the text's machine and taps through `MdText.tap`. Wiring, needs a device test | What is left after the tap's dispatch moved to `MdText`. |
| `TasksLookTest` (4): task row markers and sizes; `tasksTakesTheKeptMirrorBeforeDrawingAndRedrawsOnIt` (the VISIBLE take present and before the tree's projection, `syncStores` verbatim (its priority, `beadsNow`, the take), the skeleton by `TaskStores.skeleton()`, the age line, the redraw signature carrying `stores.signature()`, the one `forget`, on a saved-host change); other machines' reads never awaited; one skeleton for loading | Wiring, needs a device test. What the stores keep, when the skeleton ends and what a redraw compares is `PanelModel.TaskStores`', tested in `TasksLookTest.theTasksSkeletonEndsWithTheFirstAnswerAndKeptBeadsSayTheirAge`. |

### elicitation

| Pins | Replace with |
| --- | --- |
| `ElicitationSheetTest.rowsRadiosAndButtonsAreTouchSizedAndCancelIsNotRed`: Cancel's colour, the sheet's own scrim, placement over the asking pane | Wiring, needs a device test. The sizes in the same test are already checked as constants. |

### fleet (rail and Home)

| Pins | Replace with |
| --- | --- |
| `AgentNamesTest.noIdIsDrawnInTheRailOrHome`: none of nine old spellings that drew an id or a role badge is back; `updateCrumb` takes `AgentNames.crumbTitle`, and a rail row sets `AgentNames.rowMark` and `rowDescription` | Wiring, needs a device test. The bans are old spellings, not a rule a lint could state; the names and words are `AgentNames`', tested beside it. |
| `HostSamplingTest.thePollUsesTheCadenceAndOnlyAShownListRebuildsTheRail`: the poll's deadline from `HostSampling.nextPoll` and the one invalidation, behind `rebuildsRail` | Wiring, needs a device test (the call site of `HostSampling`). |
| `FleetTreeTest.homeDrawsAGroupsPmsAsTheRailDoes`: each view's section loop draws a group's PMs; Home's loop has no `continue`, names no `Kind.GROUP`, tests no `section.kind ==`, and ends with one unconditional `rows.add(group)`; the rail's only `continue` is its folded one; the rail keys and reads a section's fold as on `main` (`railFold(railKey(...))`, the `:open` rule), and Home starts it by `section.foldedAtRestOnHome()` | Wiring, needs a device test: there is no JVM renderer for either view's rows. That a grouped PM is in a section is `FleetTreeTest.aGroupedPmIsInTheSectionsHomeAndTheRailBothDraw`'s; the fold rule is `aStoredFoldKeyEndingInOpenKeepsItsMeaningOnEachView`'. |
| `FleetTreeTest.homeRedrawsWhenAPlacementChanges`: Home's redraw key includes each member's `placement()` | Wiring, needs a device test. A label's effect is `aLabelAloneChangesWhatPlacesAMemberAndAnEmptiedGroupGoes`'s. |
| `FleetReposTest.homeAndRailUseTheSameRepoProjectionAndCounts`: each view's section loop starts verbatim with its heading keyed, folded and counted by the section's own fold (the rail's with `sections(tree, true)` and its `:open` rule, as on `main`; Home's, also with `true`, by `foldedAtRestOnHome()`), sets them once, names no fold kind but the idle row's, and draws a repo's PMs and the Other agents' trees; `FleetSidebarTest.bothViewsConsumeTheSharedPlacementAndCountsWithoutAPmOverflow`; `FleetTreeTest.theRailDrawsTheSectionsAfterTheDeacon`: the loop after the Deacon, and the focused group revealed by its `group/` key; `FleetGitCountsTest.bothWorkerRenderersReadTheirOwnFolderNumbers`, `DeaconFlowTest.homeAndTheRailDriveTheSameSharedFlow` | Wiring, needs a device test. The sections' order, headings, counts and folds are `FleetTree.sections`', tested in `FleetTreeTest`. |
| `RailControllerTest.theActivityHoldsOneRailAndNoneOfItsRenderer`: the activity owns one `RailController`, and the rail's renderer and state (`refreshSidebar`, `addHostRows`, `showMachinePicker`, `createRailHostRow`, pins, the Deacon flow) live there, not in the activity | Keep while the rail is drawn by views: no behaviour test can say where code lives. Goes away with the row list below, when `RailController` renders rows it is given. |
| `FleetSidebarTest.theActiveAgentsPathUnfoldsWhenTheRailOpensAndItsRowShows`, `RailControllerTest.aTapSelectsAndRevealsButTheRailStaysOpen` | (a) The rail's open, reveal and close as a reducer, in the style of the fold-split `SplitScreen`. |
| `HostSamplingTest.theRailsSignatureSkipsMachinesItDoesNotShow`, `RailArrivalTest.theRailsSwitchesGoThroughTheWaitingTap`: wiring, needs a device test | What is left of the two pins below after their decisions moved out: the rail's signature loop and the calls into `RailArrival.Waiting`. |
| `RailPanelTest` (5): every rail action has a button and a key, the terminal takes the freed width, every change goes through `RailPanel`'s transitions, a rebuilt toolbar keeps the badge, 48 dp buttons | Wiring, needs a device test. The transitions themselves are `RailPanelTest`'s and `SplitScreenTest`'s behaviour tests. |
| `RailDragTest` (2): `theDragAndEachFrameAskTheFinger` (the listener registered; `onDrag`'s head verbatim through the location case, with nothing ahead of the switch and no `lastY`; the exit and end clearing the finger; `autoScroll`'s frame verbatim; the 48 dp edge and 18 dp speed); the long press, the lift that opens the menu, and the drop through `order.move` | Wiring, needs a device test. Where the finger is and what a frame does is `RailDrag.Finger`'s, tested in `RailDragTest.aStillFingerAtAnEdgeKeepsScrollingAndTheTargetFollows`. |
| `RailClicksTest` (3): Home and the rail wire catalogs and worktrees to primary taps, worktree opens are deduplicated and late results checked, rows press with feedback | Goes with the fleet row list above; the press feedback is wiring, needs a device test. |
| `PendingShellTest.theStripShowsItAndItsTimerLeavesOtherHostsAlone`, `TabMenuTest.theSheetAndToolbarUseIt`, `PinnedSectionTest` (2): the strip and sheet layout; `openPin` verbatim from its read of the connection through `a.switchHost` and `pinArriving` (each way's action; notes with words of their own compared without them), and `rail::openPin` handed to `PinsRail` | Wiring, needs a device test. Which way a pin opens is `PinsRail.opening`'s, tested in `PinnedSectionTest.aPinOpensOnlyAsTheVeryTerminalOnTheMachineOnScreenElseOnItsOwn`. |

### panel

| Pins | Replace with |
| --- | --- |
| `CoverPageTest.theEdgeOpensItOnTheCoverAndThePageTakesOnlyClearlySidewaysDrags`: the strip, the page's touch handling and the activity's offset | Wiring, needs a device test. What the page claims is `WorkPanelLayout.coverPageClaims`, tested beside it. |
| `EdgeStripTest.noWorkButtonAndTheEdgeYieldsToAGestureWithAnOwner`: no Work button, the strip's place, and the activity's one call to `EdgeStrip.opensRail` with what owns the gesture, after the selection, as the condition of the `if` that claims the gesture and opens the rail | Wiring, needs a device test. The pull itself is `EdgeStrip.opensRail`'s, tested beside it. |
| `HiddenPanelTest.theRestoringStripSitsInTheLowerHalfAboveTheCluster`: the restoring strip's gravity | Wiring, needs a device test. |
| `PanelClearanceTest.theActivityHandsTheClusterItselfToThePanel`, `ScreenLayoutTest.everyChangeRecomputesTheOneLayout`, `WorkPanelLayoutTest` (3) | Wiring, needs a device test. The layouts are `ScreenLayoutTest`'s, `WorkPanelLayoutTest`'s and `SplitScreenTest`'s behaviour tests. |
| `PanelModelTest.theActivityPlacesThePanelAndRoutesBackTypingAndQuotes`: Back asks the panel first, the panel's typing check, that the activity has a `quoteToDraft` (not that the panel calls it); the panel's calls into `BeadReads` verbatim (`step()`, `beadsKept`, `beadKey`, `storeFp`, `readBead`'s request, sent with `opOn` on the read's own connection, and the answer handed back on the main thread with the connection on screen then, `select`'s host-change block, the opens (a worker's own bead and a doc's link both through `opened`) and the error's tap to retry) and the activity's `liveConnection` and `opOn`; no redraw under a selection; the panel's thread | Wiring, needs a device test. Which bead is read alone, when, and what its answer does is `BeadReads`', tested in `BeadReadsTest`. |

### held (offline)

| Pins | Replace with |
| --- | --- |
| `HeldScrollEntryTest.theActivityForwardsTheDragsAndTheFlingsStepsUnchanged`: `requestScroll` only forwards to `HeldScroll.entry`, the screen's three sinks, the drag's and the fling's calls | Wiring, needs a device test (the call site of `HeldScroll.entry`). |
| `CachedSwitchTest.theCachedPaneIsShownBeforeTheConnectionIsOpened`: the cached frame is shown before the connect | Wiring, needs a device test: the order of the switch's steps. |
| `OfflineNeverDimsTest` (5): the indicator lives in the tab row, a raw shell's end, no focus wash, the indicator's touches, the collapse timing | Wiring, needs a device test (layout, focus, touch dispatch). The decisions are already in `LinkActionsTest`, `LinkBadgeTest` and `HeldScrollTest`. These pins only check that the activity follows them. |

### home

| Pins | Replace with |
| --- | --- |
| `HomeNavigationTest.homeChoicesAdvanceTheEpochAndAsyncOpensShareOneCompletionGate`: each of Home's choices begins a navigation, and each asynchronous open completes through the one gate | Wiring, needs a device test. The gate's logic is `HomeNavigation`'s, tested in the same class (a newer pick wins, an old session finishes nothing, both stages share the intent). A `navigate(action)` table would only restate which handlers call `beginNavigation`. |

### remote

| Pins | Replace with |
| --- | --- |
| `FocusByUseTest` (4): every touch, key, fold, resume and typed character counts as use; `markUsed` verbatim (`GpuiLaunch.Session.reportsUse`, then `RemoteNative.used()`) | Wiring, needs a device test: Android's event dispatch. Whether a use is reported is `GpuiLaunch.Session.reportsUse`', tested beside it. |
| `ErrorWordsTest.theRailAndHomeSayItByKind` | Goes away with the fleet row list above. |
| `HostPickTest.everySwitchsEndRunsTheWaitingPickAndPinsOpenFromAnyState`, `ConnectorSplitTest` (2): `switchHost`'s head verbatim (the `HostPick.now` call and its arms, the pending shell cleared before the network is asked), the failure callback's `HostPick.failed` arms inside a `try` whose `finally` runs the waiting pick, three calls of `runWaitingPick` in all, a pin's pick; a switch and a reconnect connect on the connector and pump on the worker, and a switch's waits are bounded together through `HostLanding` | Wiring, needs a device test: the order of the switch's steps and the threads they run on. What a pick does and how a failed switch ends are `HostPick`'s, tested in `HostPickTest`. |

### terminal

| Pins | Replace with |
| --- | --- |
| `TerminalSelectionTest.theActivityAsksSelectionFirstAndNeverForwardsItsTouches`, `SelectionCopyTest.theClipIsHerdrsMarkedSensitiveAndTheRailNeverClosesUnderASelection` | Wiring, needs a device test: the order of the touch handlers in `dispatchTerminalTouch` and the clipboard flags. The decisions inside it are tested where they live (`TerminalSelectionTest`, `RendererTouchTest`, `EdgeStrip.opensRail`). |
| `ToolbarTest.theBarIsOneLayoutAndItsMenuStartsWithSpacesAndPanes`: the bar is one layout, with its own ⋮ only for a raw shell | Wiring, needs a device test. The menu's entries are `MoreMenu`'s. |
| `MoreMenuTest.theMenuIsBuiltFromItsItemsAndEachRunsItsAction`: `showMoreActions` verbatim (comments aside): it adds every entry `MoreMenu.items` returns with its id, order and words (the panel's by cover or split), sets and tints a nonzero icon, finds the tapped entry by `MenuItem.getItemId`, runs each entry's action (Back to hosts and any unknown id finish), and shows the menu | Wiring, needs a device test (the call site of `MoreMenu`). |
| `PinchFloorTest.theHeadersAgeIsCentredWithThePinAndItsTabsNeverWrap` | Wiring, needs a device test: header padding and single-line tabs. |

### usage

| Pins | Replace with |
| --- | --- |
| `UsageFeedTest.theFeedAsksThroughAskedAndLogsItsTimingNeverItsReply`: the usage thread's call of `UsageFeed.asked`, its one log call (the timing line and outcome), and no `log(reply` or `+ reply` in `UsageFeed` or `UsageView` | Wiring, needs a device test (the call site of `asked`). |
| `UsageModelTest` (2): the sheet draws the feed, closes on a machine switch; the Usage entry asks the machine on screen | Wiring, needs a device test: the sheet's views, the pause watch and the feed's thread. A look's answers are `UsageFeedTest`'s; when the menu offers Usage is `MoreMenuTest`'s. |

### Known issues found on the way

- A group or repository whose own name ends in `:open` reads, on the rail, as one that starts
  folded: the rail's fold set (`rail_collapsed`) marks a row folded at rest by that suffix on its
  key (`FleetTree.foldedAtRest`). It predates the groups on Home. Home's group headings, new
  there, follow the rail's rule so the two agree; Home's repositories and foot sections keep
  Home's own defaults and keys, as before. Fixing it needs the stored keys moved to a form a
  name can't collide with, so no stored bit changes meaning
  (`aStoredFoldKeyEndingInOpenKeepsItsMeaningOnEachView`).
- Home ignores the saved project order (`projects.order`): on `main` for repositories and their
  PMs, now also for the named groups, which Home draws in the model's default order (groups by
  name, PMs by birth) while the rail draws Wolf's. Whoever fixes it: key each view's order by the
  profile's connection revision and by the core's id (the poll's `boot_id`), so a different core
  behind the same profile starts without the old order; keep the last non-null order across a
  listed poll without one; and hand a mirror's order to the rail without losing a non-null one to
  a later null reply or letting an obsolete revision clear a current slot (#134's reviews 3 and 4).

### Not yet migrated

These still use their own readers. They move to `SourceText` and get an entry above as their
theme is worked on.

- Free since #129 merged (the GTA send paths wait for the send-owner rework):
  `AttachRound3Test`, `AttachWiringTest`, `HeldFlushTest`,
  `composer/NativeInputTest` (ComposerBar).
- With the bar's layout work: `ActionBarTest`, `ControlLineTest`, `PaletteRolesTest`.
