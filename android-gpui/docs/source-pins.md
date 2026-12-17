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
| `FolderListingTest.backReturnsToTheFolderAndAFreshOpenForgetsTheWalk`, the trail and listing parts | (a) `FileTrail` holds the file page's walk (`FileTrailTest`: Back newest first, a fresh open forgets, a deep walk keeps its newest 32). `RefFilesTest.aFolderListingIsReadLiveAndNeverKept`. The Back wiring stays a pin, under docs. |
| `FilePagerDismissTest.anotherMachinesDocIsKeptWithItsMachineAndOpensFromThatCopyOffline`, and the read-through part of `itMovesVerticallyAndAnotherMachinesFileReadsThroughThatMachine` | (a) `DocReads` builds the file page's readers for another machine's file: live through the mirror's first pane and kept with that machine, or offline from its copies. `DocReadsTest` uses a real `RefFiles`. The slide stays a pin, under docs. |
| `HostSamplingTest.aHiddenMachinesChangeNeverRebuildsTheRail`, the poll part | (a) `HostSampling.Reply` reads a mirror's poll (unchanged, closed, empty, a new list with its revision) and says whether it rebuilds the rail; `HostSampling.nextPoll` times the next read. `sampleHost` switches on the reply. Tested in `HostSamplingTest`. |
| `RailArrivalTest.cachedRowsNeverForceTheirIdOnASwitch`, the decision | (a) `RailArrival.Waiting` takes a rail tap (a live row switches with its id; a cached one switches without it and waits) and hands the waiting tap back once, to its own machine's first list. Tested in `RailArrivalTest`. |
| `RefusedAttachTest.aFileReadOnAClosedSessionIsAnAnswerNotACrash` | (a) `FileRead.through` makes every `file.read` (the terminal's, the prefetch's, another machine's) and turns a session's failure into a reply by kind. `FileReadTest` throws a closed, a busy and a plain failure through it. |
| `MdTextTest.thePanelOpensAFileOnTheMachineItsTextCameFrom`, the dispatch | (a) `MdText.tap` sends a tapped link to Tasks (a bead), to the file on the machine the text came from (a path), or to the browser. `MdTextTest` taps each kind. |
| `CoverPageTest`, the cover page's dismiss claim | (a) `WorkPanelLayout.coverPageClaims`: rightward past the slop, clearly sideways, nothing selected (asked last). `CoverPageTest.thePageClaimsOnlyAClearlySidewaysRightwardDragWithNothingSelected`. |
| `HeldScrollEntryTest` (5), which compiled the activity's `requestScroll` and `heldFrame` verbatim with the JDK's compiler and loaded them by reflection; and `OfflineNeverDimsTest.aHeldFramesScrollReachesTheHeldFrame`, which pinned that `requestScroll` branches on nothing before `HeldScroll` | (a) `HeldScroll.entry` reads the pane on screen through `HeldScroll.Screen` and routes each signed step; `requestScroll` is `return HeldScroll.entry(scrollScreen, lines);` and the activity's `Screen` is one plain read or call per method. `HeldScrollEntryTest` (8) runs drags and flings through `entry` for every pane state, a pane that changes mid-fling, and a step nothing takes. Turning its doubt and step into `false, -lines` fails all 8. |
| `ErrorWordsTest.theRailAndHomeSayItByKind`, the part about `OpTiming.reason` | (a) `ErrorWordsTest.aFailedOpsReasonIsItsKindsWordsNeverItsMessage` calls `OpTiming.reason` with a failure whose message holds a secret. |
| `AttachRound3NewApiTest`, `AttachRound4..6Test` | Merged by class: draft tests into `ComposerDraftsTest`, URI tests into `ShareUrisTest`, share tests into the new `SharedImagesTest`. Their pins went into `attach/PasteWiringTest` unchanged. |
| `AgentFooterPreferenceTest`'s `Proxy`, and reflection on `PendingClip`'s constructor | `testing/InMemoryPrefs`, and the test-side factory `dictation/PendingClips`. |

## Pins left, by theme

Each theme is one follow-up change. *Replace with* names the behaviour test that should take
the pins' place. Where a pin checks only Android view wiring that no pure class can hold, it
says *wiring, needs a device test*: it stays as a pin, guarding against regressions, until
there is an emulator test that CI runs.

### attach

| Pins | Replace with |
| --- | --- |
| `attach/PasteWiringTest` (9): the clear's undo owner, legacy draft adoption, native paste newlines, mixed clips, the paste menu off the UI thread, paste cancelled by a pane or draft change, the upload's revision check | (a) A paste job class that owns the stamps, the mixed-clip choice and the revision check, used by both `ComposerBar` and the activity. This waits for the bar-layout work, which changes `ComposerBar`. |

### docs

| Pins | Replace with |
| --- | --- |
| `FilePagerDismissTest.itMovesVerticallyAndTheCoversPanelComesBackAsItWas`: the page's vertical slide, and the cover's panel stepping aside for a file | Wiring, needs a device test: view animation and panel visibility. |
| `FolderListingTest.systemBackStepsOutOfAFoldersEntryFirst`: Back and the edge's Back ask the file page before leaving | (a) with the rest of the terminal's Back order, when it becomes one decision. |
| `BeadsLinkTest.theRailShowsNoBeads` | Wiring, needs a device test, or (b) if it should hold for the whole app. |
| `MdTextTest.thePanelsLinksCarryTheMachineTheTextCameFrom`: the panel renders with the text's machine and taps through `MdText.tap`. Wiring, needs a device test | What is left after the tap's dispatch moved to `MdText`. |
| `TasksLookTest` (4): task row markers and sizes, kept beads drawn first and an empty read ending the skeleton, other machines' reads never awaited, one skeleton for loading | Wiring, needs a device test, apart from the skeleton's read order, which can move to `BeadsModel`. |

### elicitation

| Pins | Replace with |
| --- | --- |
| `ElicitationSheetTest.rowsRadiosAndButtonsAreTouchSizedAndCancelIsNotRed`: Cancel's colour, the sheet's own scrim, placement over the asking pane | Wiring, needs a device test. The sizes in the same test are already checked as constants. |

### fleet (rail and Home)

| Pins | Replace with |
| --- | --- |
| `FleetReposTest.homeAndRailUseTheSameRepoProjectionAndCounts`, `FleetSidebarTest.bothViewsConsumeTheSharedPlacementAndCountsWithoutAPmOverflow`, `FleetGitCountsTest.bothWorkerRenderersReadTheirOwnFolderNumbers`, `FleetTreeTest.theRailDrawsNamedGroupsAfterTheDeaconAndBeforeTheRepositories`, `DeaconFlowTest.homeAndTheRailDriveTheSameSharedFlow` | (a) One row list (as data) built from `FleetTree` and used by both `RailController` and `HomeActivity`. Then test the rows. |
| `RailControllerTest.theActivityHoldsOneRailAndNoneOfItsRenderer`: the activity owns one `RailController`, and the rail's renderer and state (`refreshSidebar`, `addHostRows`, `showMachinePicker`, `createRailHostRow`, pins, the Deacon flow) live there, not in the activity | Keep while the rail is drawn by views: no behaviour test can say where code lives. Goes away with the row list below, when `RailController` renders rows it is given. |
| `FleetSidebarTest.theActiveAgentsPathUnfoldsWhenTheRailOpensAndItsRowShows`, `RailControllerTest.aTapSelectsAndRevealsButTheRailStaysOpen` | (a) The rail's open, reveal and close as a reducer, in the style of the fold-split `SplitScreen`. |
| `HostSamplingTest.theRailsSignatureSkipsMachinesItDoesNotShow`, `RailArrivalTest.theRailsSwitchesGoThroughTheWaitingTap`: wiring, needs a device test | What is left of the two pins below after their decisions moved out: the rail's signature loop and the calls into `RailArrival.Waiting`. |
| `RailPanelTest` (5): every rail action has a button and a key, the terminal takes the freed width, every change goes through `RailPanel`'s transitions, a rebuilt toolbar keeps the badge, 48 dp buttons | Wiring, needs a device test. The transitions themselves are `RailPanelTest`'s and `SplitScreenTest`'s behaviour tests. |
| `RailDragTest` (2): the edge scroll keeps the finger in view coordinates; the long press, the lift that opens the menu, and the drop through `order.move` | (a) for the finger's view position (a pure step beside `RailDrag.scrollStep`); the rest is wiring, needs a device test. |
| `RailClicksTest` (3): Home and the rail wire catalogs and worktrees to primary taps, worktree opens are deduplicated and late results checked, rows press with feedback | Goes with the fleet row list above; the press feedback is wiring, needs a device test. |
| `PendingShellTest.theStripShowsItAndItsTimerLeavesOtherHostsAlone`, `TabMenuTest.theSheetAndToolbarUseIt`, `PinnedSectionTest` (2) | Wiring, needs a device test, for the strip and sheet layout. (a) for the open-pin check order (`Pins.verify` before `focusRemotePane`). |

### panel

| Pins | Replace with |
| --- | --- |
| `CoverPageTest.theEdgeOpensItOnTheCoverAndThePageTakesOnlyClearlySidewaysDrags`: the strip, the page's touch handling and the activity's offset | Wiring, needs a device test. What the page claims is `WorkPanelLayout.coverPageClaims`, tested beside it. |
| `EdgeStripTest.noWorkButtonAndTheEdgeYieldsToAGestureWithAnOwner` | (a) with the terminal's touch routing (selection, link row, edge, renderer) as one decision. |
| `HiddenPanelTest` (2): the menu offers the panel unfolded too; the restoring strip's gravity | Wiring, needs a device test; the menu entry follows a `MoreMenu` model once the bar work lands. |
| `PanelClearanceTest.theActivityHandsTheClusterItselfToThePanel`, `ScreenLayoutTest.everyChangeRecomputesTheOneLayout`, `WorkPanelLayoutTest` (3) | Wiring, needs a device test. The layouts are `ScreenLayoutTest`'s, `WorkPanelLayoutTest`'s and `SplitScreenTest`'s behaviour tests. |
| `PanelModelTest.theActivityPlacesThePanelAndRoutesBackTypingAndQuotes`: Back, typing and quotes reach the panel; its reads wait for typing and never redraw under a selection | (a) the panel's read gate (in flight, paused, typing) as a pure decision; the rest is wiring, needs a device test. |

### held (offline)

| Pins | Replace with |
| --- | --- |
| `CachedSwitchTest.theCachedPaneIsShownBeforeTheConnectionIsOpened`, `HostPickTest.everySwitchsEndRunsTheWaitingPickAndPinsOpenFromAnyState`, `ConnectorSplitTest` (2) | (a) A switch's steps (offline path, cached frame, connect on the connector, the waiting pick at every end) as a plan the activity carries out, tested like `HostLandingTest`. |
| `OfflineNeverDimsTest` (5): the indicator lives in the tab row, a raw shell's end, no focus wash, the indicator's touches, the collapse timing | Wiring, needs a device test (layout, focus, touch dispatch). The decisions are already in `LinkActionsTest`, `LinkBadgeTest` and `HeldScrollTest`. These pins only check that the activity follows them. |

### home

| Pins | Replace with |
| --- | --- |
| `HomeNavigationTest.homeChoicesAdvanceTheEpochAndAsyncOpensShareOneCompletionGate` | (a) Send Home's handlers through one `navigate(action)` on `HomeNavigation`, and test which actions begin a navigation. |

### remote

| Pins | Replace with |
| --- | --- |
| `FocusByUseTest` (4): every touch, key, fold, resume and typed character counts as use | Wiring, needs a device test: Android's event dispatch. The one decision (only a Herdr session reports use) could become a pure function. |
| `ErrorWordsTest.theRailAndHomeSayItByKind` | Goes away with the fleet row list above. |
| `OpTimingTest.theUsageLookIsTimed` | (a) A test of `UsageFeed` with a fake look. |

### terminal

| Pins | Replace with |
| --- | --- |
| `TerminalSelectionTest.theActivityAsksSelectionFirstAndNeverForwardsItsTouches`, `SelectionCopyTest.theClipIsHerdrsMarkedSensitiveAndTheRailNeverClosesUnderASelection` | (a) Touch routing as one decision (selection, link row, renderer), in the style of `RendererTouchTest`. The clipboard flags: wiring, needs a device test. |
| `ToolbarTest.theBarIsOneLayoutAndItsMenuStartsWithSpacesAndPanes` | (a) A menu model, from the planned `MoreMenuModel`. |
| `PinchFloorTest.theHeadersAgeIsCentredWithThePinAndItsTabsNeverWrap` | Wiring, needs a device test: header padding and single-line tabs. |

### usage

| Pins | Replace with |
| --- | --- |
| `UsageModelTest` (2): the sheet draws the feed, closes on a machine switch, the menu offers Usage only with Herdr | (a) `UsageFeed`'s answers (kept, switched) are testable now. The menu entry follows `MoreMenuModel`. |

### Not yet migrated

These still use their own readers. They move to `SourceText` and get an entry above as their
theme is worked on.

- Owned by open work, not to be touched until it lands: `AgentNamesTest`, `AttachRound3Test`,
  `AttachWiringTest`, `HeldFlushTest`, `KbTalk*Test`, `composer/NativeInputTest` (ComposerBar).
- With the bar's layout work: `ActionBarTest`, `ControlLineTest`, `PaletteRolesTest`.
