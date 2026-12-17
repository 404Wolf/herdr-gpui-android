# Testing the phone app

How the Android app in `android-gpui/` is tested, how to run its tests, and how to add one.
Commands below run from the repository root unless they say otherwise.

## Layers

| Layer | Where | What it proves | How to run |
| --- | --- | --- | --- |
| JVM unit tests | `app/src/test/java` | The app's decisions (queues, drafts, routing, layout numbers, parsing), on plain Java classes with no device | `just phone-test-jvm` |
| Native crate tests | `rust/` | The GPUI client's Rust side: the remote transport, session state, the golden cases' source | `just phone-test-rust` |
| Host script checks | `scripts/test-*.py`, `tests/run-ime.sh`, `../android/tests/run.sh` | Release tooling, the IME action policy, the shared Java core in `../android` | As in `.github/workflows/android.yml`'s *Host regressions* step |
| VM runtime tests | `vm-tests/` | The real APK on an emulator: the activity starts, JNI loads, frames paint, keys arrive | [`vm-tests/README.md`](vm-tests/README.md); needs a disposable emulator |
| On a phone | by hand | Fonts, touch, the keyboard, folding | Device notes in [`TITAN-2-ELITE.md`](TITAN-2-ELITE.md) and the release notes |

`just phone-test` runs the first two. CI runs the first three on every pull request and only
compiles the VM runtime tests (`:app:compileVmTests`); running them on an emulator is a
separate, manual step.

Most new tests belong in the first layer. Logic that only an emulator can check (Android's
view and event dispatch, clipboard flags) belongs in `vm-tests/`.

## Running

The JVM tests need JDK 17 and an Android SDK in `ANDROID_HOME`; Gradle compiles against
`android.jar` but the tests never call into it.

```sh
just phone-test                                  # JVM, then Rust
just phone-test-jvm                              # all JVM tests
just phone-test-jvm --tests '*OutboxTest'        # one class
just phone-test-jvm --tests 'dev.herdr.android.OutboxTest.aSendBeforeTheStartupLoadKeepsTheQueueAlreadyOnDisk'
just phone-test-rust                             # the native crate
just phone-test-rust core_session                # Rust tests whose path contains "core_session"
```

Reports land in `app/build/reports/tests/testDebugUnitTest/index.html`. A Gradle run of the
JVM tests takes a few minutes and a few GB of memory; on a shared machine run it at low
priority.

## Layout

The app's main sources live in one Java package, `dev.herdr.android`, and many classes are
package-private. Tests are grouped by **folder** but stay in that **package**, so they can
reach those classes without widening them:

```
app/src/test/java/dev/herdr/android/
  attach/       images and files into a pane: share intents, URIs, uploads
  composer/     the text box: drafts, offered drafts, chips, the keyboard
  dictation/    speech to text: recognizers, audio, the dictation server
  docs/         the file pager, Markdown, syntax, beads, tasks
  elicitation/  an agent's question sheet
  fleet/        the rail and Home's machines, repos, agents and pins
  held/         offline: held frames, scrolling while held, the link badge
  home/         Home's navigation
  outbox/       held messages: the outbox, the courier, send hand-off, machine bindings
  panel/        the work panel and its place on screen: cover page, edge strip, its width
  remote/       connections: transport, host picks, focus, error words, timing
  terminal/     the terminal screen: renderer touches, selection, toolbar, pinch
  usage/        the usage sheet
  testing/      shared fakes and builders
  *.java        classes not yet sorted: the composer's and the bar's (some owned by open
                work), the split screen and fold posture, gestures, and the source rules
```

Pick the folder of the feature the class serves. The folder does not set the package: a test
takes the package of the production class it tests, so it can reach package-private members.
Most app classes are in `dev.herdr.android`, so most tests say `package dev.herdr.android;`
whatever their folder. Classes in a subpackage keep theirs: the tests of
`dev.herdr.android.dictation` are in `dictation/` with that package, beside tests of
`dev.herdr.android` classes in the same folder. Follow the package of the files next to yours.

In `testing/`, helpers that know nothing of the app (`FakeClock`, `FakeScheduler`,
`InMemoryPrefs`, `Goldens`, `SourceText`) are public classes in their own package,
`dev.herdr.android.testing`; the builders of app types (`Machines`, `Targets`, `Messages`)
stay in `dev.herdr.android` because those types are package-private.

## Shared support

Use these before writing a new fake. They live in `testing/`:

| Class | For |
| --- | --- |
| `FakeClock` | Time as a `LongSupplier` that moves only when the test calls `advance` or `set` |
| `FakeScheduler` | A `ScheduledExecutorService` on a `FakeClock`: delayed work runs when the test advances time |
| `InMemoryPrefs` | `SharedPreferences` in memory; `reopened()` reads what was committed, as after a restart |
| `Machines` | A `MachineKey` per test host name (`Machines.of("a")`), and `Machines.MACRO` |
| `Targets` | Outbox targets: `Targets.pane(host, pane)`, `Targets.of(machine, profile, session, pane)`, or `Targets.on(machine)` as a builder |
| `Messages` | Outbox messages and timestamps: `Messages.at(t)`, `Messages.add(outbox, ...)` |
| `Goldens` | Loads a `*-cases.json` golden file from `src/test/resources` |
| `SourceText` | Reads app source as text. Only for the pins listed in [`docs/source-pins.md`](docs/source-pins.md); see below |

Dictation has its own rig in `dictation/`: `Rig`, `FakeRecognizer`, `FakeServer`,
`ScriptedMic`, `ServerMessages`, `TestMain` (the main thread on an executor) and
`PendingClips` (a factory for `PendingClip`).

## Fixtures

- **Golden cases.** `src/test/resources/*-cases.json` hold inputs with the answers the
  desktop gives for them, so the phone and the desktop agree on the rail's order, the
  project model and beads. A test reads one with `Goldens.load(name)`; the native crate reads
  `order-cases.json` too. When the desktop's rule changes, take the new file from the desktop;
  never edit an expected value by hand to make a test pass.
- **Files on disk.** Use JUnit's `@Rule TemporaryFolder`, and pass the folder or file to the
  class under test. Reopen with a fresh instance to test what survives a restart.
- **Time and threads.** Inject `FakeClock` or `FakeScheduler`. Never sleep in a test; advance
  the clock.
- **Builders over copies.** If two test classes build the same value, move the builder to
  `testing/` (generic) or the domain folder (specific to one feature).

## Naming

- A test class is named after the production class it tests: `OutboxTest` tests `Outbox`.
  A test that follows one feature through several classes is `<Feature>ScenarioTest`.
- A test method is a sentence about behaviour, in camel case:
  `aColdSendIntoAFullQueueIsRefusedAndTheQueueKept`. Say what happens, not which method
  is called.
- No review rounds, PR numbers, issue numbers or dates in class or method names. A test
  found in review goes into the class it tests, under a name that says what it checks.
- No `Round`, `Fix` or `Regression` in names, and no prefixes naming who asked. The
  behaviour is the name.

These rules apply to every new class and method. Some older names in files that other open
work owns (at the folder root, and `composer/NativeInputTest`) still carry request or round
prefixes; rename them when that work lands, not in passing.

## Adding a test

1. Find the class that makes the decision. If the decision is inside an activity or a view,
   move it into a small class with no Android types (a pure function or a model), call it
   from the activity, and test that class. That move is the only production change a test
   should need.
2. Put the test in the domain folder of the feature, package `dev.herdr.android`, named
   after the class. Add to the existing test class if there is one.
3. Build inputs with `testing/` helpers; inject time, files and executors.
4. Assert on results and state the user would see, not on which private method ran.
5. Run it: `just phone-test-jvm --tests '*YourClassTest'`, then the whole suite.

What a test must not do:

- Read the app's source as text (see below).
- Use reflection to reach private members or construct private classes. If a test needs a
  way in, add a package-private constructor or factory.
- Copy production logic into the test to compute the expected value.

## Source text

Older tests read the app's `.java` source and check that some text is there. They pin the
spelling of code, not what it does. No new ones: write a behaviour test (above) instead.

The ones left are listed in [`docs/source-pins.md`](docs/source-pins.md) by theme, with the
behaviour test that should replace each. The migrated ones read source through
`testing/SourceText`, which drops Java comments before any match (so commented-out
wiring fails a pin; it does not understand text blocks, which the app has none of), and carry a comment pointing to their entry, so
`grep -rn 'SourceText\.' app/src/test` finds them. Pins not yet migrated still use
`TerminalSource` or their own readers; the ledger's last section lists those files.
When a pin's replacement lands, delete the pin and move its ledger entry to *Retired*, one
line per old test name, saying what replaced it. The replacement must fail on the same mutation
the pin caught; where the behaviour test starts below the call site, keep a narrow pin on just
that call site, marked *wiring, needs a device test*, and name it in the retirement line.

Rules that hold for every line of the app, such as the minimum API level or "no toasts", are
lint, not tests of a feature. They live in `SourceRulesTest`.

## History

Reports of what was checked for earlier releases are kept in [`docs/history/`](docs/history/):

- [`VM-TESTS.md`](docs/history/VM-TESTS.md): the first emulator runs of the GPUI build
- [`VALIDATION.md`](docs/history/VALIDATION.md): the GPUI preview's build and runtime checks
- [`COMPACT-VALIDATION.md`](docs/history/COMPACT-VALIDATION.md): the Compact (Titan 2 Elite) release
- [`QUICK-COMMANDS-VALIDATION.md`](docs/history/QUICK-COMMANDS-VALIDATION.md): the command palette
- [`IME-ACTION-VALIDATION.md`](docs/history/IME-ACTION-VALIDATION.md): the keyboard's action key
- [`REMOTE-VALIDATION.md`](docs/history/REMOTE-VALIDATION.md): the remote (HTTPS) build
- [`TRANSPORT-COMPAT-VALIDATION.md`](docs/history/TRANSPORT-COMPAT-VALIDATION.md): transport compatibility cases

They describe the code as it was then; the commands in them may no longer work.
